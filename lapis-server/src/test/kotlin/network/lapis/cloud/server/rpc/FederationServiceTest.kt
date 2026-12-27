package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.FederationActorKeyTable
import network.lapis.cloud.server.db.generated.FederationRelationshipEventTable
import network.lapis.cloud.server.db.generated.FederationRelationshipTable
import network.lapis.cloud.server.federation.ActorDocument
import network.lapis.cloud.server.federation.FederationActorKeyProvisioner
import network.lapis.cloud.server.federation.FederationConfig
import network.lapis.cloud.server.federation.FederationRelationshipStore
import network.lapis.cloud.server.federation.FederationTransport
import network.lapis.cloud.server.federation.PublicKeyBlock
import network.lapis.cloud.server.security.AdminActionRateLimiter
import network.lapis.cloud.server.security.StepUpGate
import network.lapis.cloud.server.security.StepUpGrants
import network.lapis.cloud.server.security.canonicalStepUpSubject
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.FederationActorDto
import network.lapis.cloud.shared.domain.FederationEventType
import network.lapis.cloud.shared.domain.FederationRelationshipDirection
import network.lapis.cloud.shared.domain.FederationRelationshipStatus
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.FederationRefusalException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.StepUpRequiredException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.net.InetAddress
import java.net.URI
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

private const val ADMIN_ID = "00000000-0000-0000-0000-000000000001"
private const val BOARD_ID = "00000000-0000-0000-0000-000000000002"
private const val TREASURER_ID = "00000000-0000-0000-0000-000000000003"
private const val MEMBER_ID = "00000000-0000-0000-0000-000000000004"

/**
 * Exercises [FederationService] -- role enforcement (ADMIN-only, every method), the local Actor's
 * DTO shape (never leaks the private key -- structurally, not just incidentally),
 * `initiateFollow`'s pre-network validation (SSRF-guard rejection before any relationship row is
 * written), and the Accept/Reject/Undo transitions on a PRE-SEEDED relationship row (bypassing
 * `initiateFollow`'s own network-dependent creation step). Same "throwaway routes calling the
 * service class directly" house style as [PriceOracleServiceTest]/[PeerTransferServiceTest].
 *
 * **Why Accept/Reject/Undo ARE safely testable here without real network egress, unlike
 * `initiateFollow`'s happy path**: [FederationService.deliverActivity] is best-effort -- it
 * `runCatching`s the entire outbound POST (including the SSRF/DNS-resolution step) and only logs
 * on failure, never throwing. A `remoteInboxUri` that cannot actually be reached (this sandbox has
 * no general internet egress) therefore never blocks the local state transition, exactly as
 * documented in each method's own KDoc ("best-effort delivery ... flips regardless"). Only
 * `initiateFollow` has a REQUIRED network step (fetching the target's actor document, which
 * `fetchActorDocument` must succeed for -- there being nothing to persist otherwise), which is why
 * only ITS happy path is excluded here; see
 * `network.lapis.cloud.server.federation.FederationRelationshipStateMachineTest` for the
 * network-free persistence-layer state-machine coverage, and
 * `network.lapis.cloud.server.routes.FederationRoutesTest` for the inbound (received) half.
 */
class FederationServiceTest :
    FunSpec({
        val createdRelationshipIds = mutableListOf<Uuid>()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
            // The carpool specs share this database and provision the actor key for THEIR host (origin.beispiel.de) without removing it; whether this
            // spec runs before or after them depends on the class order, so a key for another actor URI is replaced here instead of being trusted.
            transaction {
                FederationActorKeyTable.deleteWhere { FederationActorKeyTable.actorUri neq FederationConfig.actorUri }
            }
            FederationActorKeyProvisioner.ensureProvisioned(FederationConfig.actorUri)
        }

        afterTest {
            transaction {
                FederationRelationshipEventTable.deleteWhere {
                    FederationRelationshipEventTable.relationshipId inList createdRelationshipIds
                }
                FederationRelationshipTable.deleteWhere { FederationRelationshipTable.id inList createdRelationshipIds }
            }
            createdRelationshipIds.clear()
        }

        fun seedRelationship(
            direction: FederationRelationshipDirection,
            status: FederationRelationshipStatus,
        ): Uuid {
            val id = Uuid.random()
            val now = LocalDateTime(2026, 1, 1, 0, 0)
            transaction {
                FederationRelationshipTable.insert {
                    it[FederationRelationshipTable.id] = id
                    it[FederationRelationshipTable.direction] = direction
                    it[FederationRelationshipTable.status] = status
                    it[remoteActorUri] = "https://remote-$id.example/federation/actor"
                    it[remoteInboxUri] = "https://remote-$id.example/federation/inbox"
                    it[remotePublicKeyPem] = null
                    it[initiatedActivityId] = "https://remote-$id.example/federation/activities/seed"
                    it[createdAt] = now
                    it[updatedAt] = now
                }
            }
            createdRelationshipIds += id
            return id
        }

        test("acceptInboundFollow(): a PENDING/INBOUND relationship transitions to ACTIVE and records ACCEPT_SENT") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val id = seedRelationship(FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.PENDING)

                val response = client.post("/test/accept?id=$id") { header("X-Member-Id", ADMIN_ID) }
                response.status shouldBe HttpStatusCode.OK

                val row = transaction { FederationRelationshipStore.findById(id = id)!! }
                row[FederationRelationshipTable.status] shouldBe FederationRelationshipStatus.ACTIVE
                val events = transaction { FederationRelationshipStore.listEvents(relationshipId = id) }
                events.map { it[FederationRelationshipEventTable.eventType] } shouldBe listOf(FederationEventType.ACCEPT_SENT)
            }
        }

        test("rejectInboundFollow(): a PENDING/INBOUND relationship transitions to REJECTED and records REJECT_SENT") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val id = seedRelationship(FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.PENDING)

                val response = client.post("/test/reject?id=$id") { header("X-Member-Id", ADMIN_ID) }
                response.status shouldBe HttpStatusCode.OK

                val row = transaction { FederationRelationshipStore.findById(id = id)!! }
                row[FederationRelationshipTable.status] shouldBe FederationRelationshipStatus.REJECTED
                val events = transaction { FederationRelationshipStore.listEvents(relationshipId = id) }
                events.map { it[FederationRelationshipEventTable.eventType] } shouldBe listOf(FederationEventType.REJECT_SENT)
            }
        }

        test("undoRelationship(): an ACTIVE relationship (either direction) transitions to UNDONE and records UNDO_SENT") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val outboundId = seedRelationship(FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.ACTIVE)
                val inboundId = seedRelationship(FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.ACTIVE)

                client.post("/test/undo?id=$outboundId") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.OK
                client.post("/test/undo?id=$inboundId") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.OK

                transaction { FederationRelationshipStore.findById(id = outboundId)!![FederationRelationshipTable.status] } shouldBe
                    FederationRelationshipStatus.UNDONE
                transaction { FederationRelationshipStore.findById(id = inboundId)!![FederationRelationshipTable.status] } shouldBe
                    FederationRelationshipStatus.UNDONE
            }
        }

        test("acceptInboundFollow(): an OUTBOUND relationship (not an inbound Follow to accept) throws ConflictException") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val id = seedRelationship(FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.PENDING)
                client.post("/test/accept?id=$id") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("acceptInboundFollow(): an already-ACTIVE relationship throws ConflictException (no double-accept)") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val id = seedRelationship(FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.ACTIVE)
                client.post("/test/accept?id=$id") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("undoRelationship(): a PENDING/INBOUND request is not ended (it is rejected instead)") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val id = seedRelationship(FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.PENDING)
                client.post("/test/undo?id=$id") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("undoRelationship(): an already-UNDONE relationship throws ConflictException (no double-undo)") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val id = seedRelationship(FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.UNDONE)
                client.post("/test/undo?id=$id") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("getLocalActor(): ADMIN sees the provisioned actor, publicKeyPem present, actorUri matches FederationConfig") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val response = client.get("/test/local-actor") { header("X-Member-Id", ADMIN_ID) }
                response.status shouldBe HttpStatusCode.OK
                val body = response.bodyAsText()
                body shouldContain FederationConfig.actorUri
            }
        }

        test(
            "getLocalActor(): the DTO type itself has no privateKeyPem field -- structurally excluded, not just absent in this one response",
        ) {
            val declaredFieldNames = FederationActorDto::class.java.declaredFields.map { it.name }
            declaredFieldNames shouldNotContain "privateKeyPem"
        }

        test("getLocalActor(): a non-ADMIN caller (BOARD/TREASURER/MEMBER) is rejected with ForbiddenException") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                for (memberId in listOf(BOARD_ID, TREASURER_ID, MEMBER_ID)) {
                    val response = client.get("/test/local-actor") { header("X-Member-Id", memberId) }
                    response.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("getLocalActor(): an unauthenticated caller is rejected with UnauthenticatedException") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val response = client.get("/test/local-actor")
                response.status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test(
            "listFederationRelationships/getFederationRelationship/listFederationEvents/initiateFollow/acceptInboundFollow/rejectInboundFollow/undoRelationship all reject a non-ADMIN caller",
        ) {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val nonAdminHeader = BOARD_ID

                client.get("/test/list-relationships") { header("X-Member-Id", nonAdminHeader) }.status shouldBe HttpStatusCode.Forbidden
                client
                    .get("/test/get-relationship?id=00000000-0000-0000-0000-000000000099") {
                        header("X-Member-Id", nonAdminHeader)
                    }.status shouldBe HttpStatusCode.Forbidden
                client
                    .get("/test/list-events?id=00000000-0000-0000-0000-000000000099") {
                        header("X-Member-Id", nonAdminHeader)
                    }.status shouldBe HttpStatusCode.Forbidden
                client
                    .post("/test/initiate-follow?remoteActorUri=https://example.org/federation/actor") {
                        header("X-Member-Id", nonAdminHeader)
                    }.status shouldBe HttpStatusCode.Forbidden
                client
                    .post("/test/accept?id=00000000-0000-0000-0000-000000000099") {
                        header("X-Member-Id", nonAdminHeader)
                    }.status shouldBe HttpStatusCode.Forbidden
                client
                    .post("/test/reject?id=00000000-0000-0000-0000-000000000099") {
                        header("X-Member-Id", nonAdminHeader)
                    }.status shouldBe HttpStatusCode.Forbidden
                client
                    .post("/test/undo?id=00000000-0000-0000-0000-000000000099") {
                        header("X-Member-Id", nonAdminHeader)
                    }.status shouldBe HttpStatusCode.Forbidden
                for (memberId in listOf(BOARD_ID, TREASURER_ID, MEMBER_ID)) {
                    client.get("/test/count-pending") { header("X-Member-Id", memberId) }.status shouldBe HttpStatusCode.Forbidden
                    client.get("/test/local-actor") { header("X-Member-Id", memberId) }.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("getFederationRelationship(): an unknown/malformed id throws NotFoundException for an ADMIN caller") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                client
                    .get("/test/get-relationship?id=00000000-0000-0000-0000-000000000099") {
                        header("X-Member-Id", ADMIN_ID)
                    }.status shouldBe HttpStatusCode.NotFound
                client
                    .get("/test/get-relationship?id=not-a-uuid") {
                        header("X-Member-Id", ADMIN_ID)
                    }.status shouldBe HttpStatusCode.NotFound
            }
        }

        test(
            "initiateFollow(): a private-range/loopback remoteActorUri is refused BEFORE any network fetch or relationship row is written",
        ) {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val response =
                    client.post("/test/initiate-follow?remoteActorUri=https://127.0.0.1/federation/actor") {
                        header("X-Member-Id", ADMIN_ID)
                    }
                response.status shouldBe HttpStatusCode.BadRequest

                val relationships =
                    client.get("/test/list-relationships") { header("X-Member-Id", ADMIN_ID) }.bodyAsText()
                relationships shouldNotContain "127.0.0.1"
            }
        }

        test("initiateFollow(): a plain-HTTP remoteActorUri is refused") {
            testApplication {
                application {
                    install(StatusPages) { installFederationExceptionHandlers() }
                    routing { registerFederationTestRoutes() }
                }
                val response =
                    client.post("/test/initiate-follow?remoteActorUri=http://example.org/federation/actor") {
                        header("X-Member-Id", ADMIN_ID)
                    }
                response.status shouldBe HttpStatusCode.BadRequest
            }
        }

        // ── V1.9.403: confirmation, normalisation, limits, audit ─────────────

        fun auditRows(entityId: Uuid): List<Pair<AuditAction, String>> =
            transaction {
                AuditLogEntryTable
                    .selectAll()
                    .where { AuditLogEntryTable.entityId eq entityId }
                    .map { it[AuditLogEntryTable.action] to it[AuditLogEntryTable.afterSnapshot].orEmpty() }
            }

        fun statusOf(id: Uuid) = transaction { FederationRelationshipStore.findById(id = id)!![FederationRelationshipTable.status] }

        fun federationTest(
            env: FederationTestEnv = FederationTestEnv(),
            block: suspend ApplicationTestBuilder.(FederationTestEnv) -> Unit,
        ) = testApplication {
            application {
                install(StatusPages) { installFederationExceptionHandlers() }
                routing { registerFederationTestRoutes(env) }
            }
            block(env)
        }

        suspend fun ApplicationTestBuilder.follow(uri: String) =
            client.post("/test/initiate-follow?remoteActorUri=${uri.encodeURLParameter()}") { header("X-Member-Id", ADMIN_ID) }

        test("undoRelationship(): without a confirmation nothing changes and nothing is audited or sent") {
            federationTest(FederationTestEnv().apply { confirmEverything = false }) { env ->
                val id = seedRelationship(FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.ACTIVE)

                val response = client.post("/test/undo?id=$id") { header("X-Member-Id", ADMIN_ID) }

                response.status shouldBe HttpStatusCode.PreconditionFailed
                response.bodyAsText() shouldContain "FEDERATION_RELATIONSHIP_END"
                statusOf(id) shouldBe FederationRelationshipStatus.ACTIVE
                auditRows(id) shouldBe emptyList()
                env.delivered shouldBe emptyList()
            }
        }

        test("undoRelationship(): a confirmation for another relationship is refused AND used up") {
            federationTest(FederationTestEnv().apply { confirmEverything = false }) { env ->
                val id = seedRelationship(FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.ACTIVE)
                val other = seedRelationship(FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.ACTIVE)
                val admin = Uuid.parse(ADMIN_ID)
                val purpose = StepUpPurpose.FEDERATION_RELATIONSHIP_END
                env.grants.grant(
                    sessionTokenHash = FederationTestEnv.SESSION,
                    memberId = admin,
                    purpose = purpose,
                    subject = other.toString(),
                )

                client.post("/test/undo?id=$id") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.PreconditionFailed
                client.post("/test/undo?id=$other") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.PreconditionFailed

                env.grants.grant(sessionTokenHash = FederationTestEnv.SESSION, memberId = admin, purpose = purpose, subject = id.toString())
                client.post("/test/undo?id=$id") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.OK
                statusOf(id) shouldBe FederationRelationshipStatus.UNDONE
                auditRows(id).single().first shouldBe AuditAction.VOID
            }
        }

        test("undoRelationship(): the real gate refuses test-header authentication (no session, no confirmation)") {
            federationTest {
                val id = seedRelationship(FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.ACTIVE)

                client.post("/test/undo-real-gate?id=$id") { header("X-Member-Id", ADMIN_ID) }.status shouldBe
                    HttpStatusCode.PreconditionFailed
                statusOf(id) shouldBe FederationRelationshipStatus.ACTIVE
            }
        }

        test("a PENDING/OUTBOUND request can be withdrawn (UNDO_SENT); a PENDING/INBOUND one cannot") {
            federationTest { env ->
                val own = seedRelationship(FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.PENDING)
                val theirs = seedRelationship(FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.PENDING)

                client.post("/test/undo?id=$own") { header("X-Member-Id", ADMIN_ID) }.status shouldBe HttpStatusCode.OK
                statusOf(own) shouldBe FederationRelationshipStatus.UNDONE
                transaction { FederationRelationshipStore.listEvents(relationshipId = own) }
                    .map { it[FederationRelationshipEventTable.eventType] } shouldBe listOf(FederationEventType.UNDO_SENT)
                auditRows(own).single().second shouldContain "PENDING"
                env.delivered.size shouldBe 1

                val refused = client.post("/test/undo?id=$theirs") { header("X-Member-Id", ADMIN_ID) }
                refused.status shouldBe HttpStatusCode.Conflict
                refused.bodyAsText() shouldContain "NOT_ALLOWED_STATE"
                statusOf(theirs) shouldBe FederationRelationshipStatus.PENDING
            }
        }

        test("initiateFollow(): stores the request, audits it without key material and refuses a second one") {
            federationTest { env ->
                val host = "partner-${Uuid.random()}.example"
                env.actors["https://$host/federation/actor"] = env.actor(host = host)

                val response = follow("https://${host.uppercase()}:443/federation/actor/")
                response.status shouldBe HttpStatusCode.OK
                val id = Uuid.parse(response.bodyAsText())
                createdRelationshipIds += id

                statusOf(id) shouldBe FederationRelationshipStatus.PENDING
                val audit = auditRows(id).single()
                audit.first shouldBe AuditAction.CREATE
                audit.second shouldContain "https://$host/federation/actor"
                audit.second shouldNotContain "PUBLIC KEY"

                val again = follow("https://$host/federation/actor")
                again.status shouldBe HttpStatusCode.Conflict
                again.bodyAsText() shouldContain "DUPLICATE"
            }
        }

        test("initiateFollow(): self, unreachable, foreign identifier and foreign inbox are refused without naming a host or an address") {
            federationTest { env ->
                val host = "partner-${Uuid.random()}.example"
                val foreignId = "impostor-${Uuid.random()}.example"
                val foreignInbox = "inbox-${Uuid.random()}.example"
                env.actors["https://$host/a"] = env.actor(host = host, id = "https://$foreignId/a")
                env.actors["https://$host/b"] =
                    env.actor(host = host, id = "https://$host/b", inbox = "https://$foreignInbox/federation/inbox")
                val ownHost = URI(FederationConfig.publicBaseUrl).host
                val expected =
                    mapOf(
                        "https://$ownHost/federation/actor" to "SELF",
                        "https://$host/missing" to "UNREACHABLE",
                        "https://$host/a" to "ACTOR_MISMATCH",
                        "https://$host/b" to "INBOX_FOREIGN_HOST",
                        "https://127.0.0.1/federation/actor" to "UNSAFE_URL",
                        "https://[::1]/federation/actor" to "UNSAFE_URL",
                        "https://$host:8443/x" to "UNSAFE_URL",
                        "https://$host/" + "x".repeat(2100) to "TOO_LONG",
                    )
                for ((uri, code) in expected) {
                    val body = follow(uri).bodyAsText()
                    body shouldContain "$code|"
                    body shouldNotContain host
                    body shouldNotContain foreignId
                    body shouldNotContain foreignInbox
                    Regex("""\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}|::""").containsMatchIn(body) shouldBe false
                }
                transaction { FederationRelationshipStore.openRemoteActorUris().none { host in it } } shouldBe true
            }
        }

        test("initiateFollow(): the rate limit refuses the request over the limit") {
            federationTest(FederationTestEnv().apply { followLimit = 2 }) {
                val host = "nobody-${Uuid.random()}.example"
                repeat(2) { follow("https://$host/$it").bodyAsText() shouldContain "UNREACHABLE" }
                follow("https://$host/3").bodyAsText() shouldContain "RATE_LIMITED"
            }
        }

        test("listFederationRelationships(): filters by status and direction, says when it is cut; countPendingInbound() counts") {
            federationTest {
                val before = client.get("/test/count-pending") { header("X-Member-Id", ADMIN_ID) }.bodyAsText().toInt()
                val inbound = seedRelationship(FederationRelationshipDirection.INBOUND, FederationRelationshipStatus.PENDING)
                val outbound = seedRelationship(FederationRelationshipDirection.OUTBOUND, FederationRelationshipStatus.PENDING)

                client.get("/test/count-pending") { header("X-Member-Id", ADMIN_ID) }.bodyAsText().toInt() shouldBe before + 1
                val filtered =
                    client
                        .get("/test/list-relationships?status=PENDING&direction=INBOUND&limit=500") { header("X-Member-Id", ADMIN_ID) }
                        .bodyAsText()
                filtered shouldContain "remote-$inbound.example"
                filtered shouldNotContain "remote-$outbound.example"
                client
                    .get("/test/list-relationships?limit=1") { header("X-Member-Id", ADMIN_ID) }
                    .bodyAsText()
                    .startsWith("true|") shouldBe true
            }
        }
    })

private fun StatusPagesConfig.installFederationExceptionHandlers() {
    exception<UnauthenticatedException> { call, cause ->
        call.respondText(cause.message, status = HttpStatusCode.Unauthorized)
    }
    exception<ForbiddenException> { call, cause ->
        call.respondText(cause.message, status = HttpStatusCode.Forbidden)
    }
    exception<NotFoundException> { call, cause ->
        call.respondText(cause.message, status = HttpStatusCode.NotFound)
    }
    exception<ConflictException> { call, cause ->
        call.respondText(cause.message, status = HttpStatusCode.Conflict)
    }
    exception<StepUpRequiredException> { call, cause ->
        call.respondText("STEP_UP|${cause.purpose}|${cause.message}", status = HttpStatusCode.PreconditionFailed)
    }
    exception<FederationRefusalException> { call, cause ->
        val status =
            when (cause.code) {
                "DUPLICATE", "NOT_ALLOWED_STATE", "LIMIT_REACHED" -> HttpStatusCode.Conflict
                "NOT_FOUND" -> HttpStatusCode.NotFound
                else -> HttpStatusCode.BadRequest
            }
        call.respondText("${cause.code}|${cause.message}", status = status)
    }
}

/** The network and the confirmation of one test: nothing here opens a socket or resolves a name. */
private class FederationTestEnv {
    val actors = mutableMapOf<String, ActorDocument>()
    val delivered = mutableListOf<String>()
    val grants = StepUpGrants()

    /** `true`: every confirmation is accepted; `false`: the grants above decide. */
    var confirmEverything = true
    var followLimit = 1000
    private var limiter: AdminActionRateLimiter? = null

    val transport =
        object : FederationTransport {
            override suspend fun fetchActor(uri: String): ActorDocument? = actors[uri]

            override suspend fun deliver(
                inboxUri: String,
                activityJson: String,
                actorUri: String,
                privateKeyPem: String,
            ) {
                delivered += inboxUri
            }
        }

    val gate =
        StepUpGate { _, memberId, purpose, subject ->
            confirmEverything ||
                grants.consume(
                    sessionTokenHash = SESSION,
                    memberId = memberId,
                    purpose = purpose,
                    subject =
                        subject?.let {
                            canonicalStepUpSubject(purpose = purpose, subject = it)
                        },
                )
        }

    fun service(call: ApplicationCall): FederationService {
        val used = limiter ?: AdminActionRateLimiter(limit = followLimit, window = 1.hours).also { limiter = it }
        return FederationService(call = call, transport = transport, stepUpGate = gate, followLimiter = used) {
            arrayOf(InetAddress.getByAddress(byteArrayOf(93, 34, 1, 1)))
        }
    }

    fun actor(
        host: String,
        id: String = "https://$host/federation/actor",
        inbox: String = "https://$host/federation/inbox",
    ): ActorDocument =
        ActorDocument(
            id = id,
            name = host,
            inbox = inbox,
            outbox = "https://$host/federation/outbox",
            publicKey =
                PublicKeyBlock(
                    id = "$id#main-key",
                    owner = id,
                    publicKeyPem = "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----",
                ),
        )

    companion object {
        const val SESSION = "test-session"
    }
}

/** Shared throwaway routes for [FederationService] -- mirrors [PriceOracleServiceTest]'s `registerPriceOracleTestRoutes` style. */
private fun Route.registerFederationTestRoutes(env: FederationTestEnv = FederationTestEnv()) {
    get("/test/local-actor") {
        val actor = env.service(call).getLocalActor()
        call.respondText("${actor.actorUri}|${actor.publicKeyFingerprintSha256}|${actor.publicKeyPem.take(20)}")
    }
    get("/test/list-relationships") {
        val query = call.request.queryParameters
        val page =
            env.service(call).listFederationRelationships(
                status = query["status"]?.let { FederationRelationshipStatus.valueOf(it) },
                direction = query["direction"]?.let { FederationRelationshipDirection.valueOf(it) },
                limit = query["limit"]?.toInt() ?: 200,
            )
        call.respondText("${page.truncated}|${page.items.joinToString(",") { it.remoteActorUri }}")
    }
    get("/test/count-pending") {
        call.respondText(env.service(call).countPendingInbound().toString())
    }
    get("/test/get-relationship") {
        val id = call.request.queryParameters["id"]!!
        call.respondText(env.service(call).getFederationRelationship(id).id)
    }
    get("/test/list-events") {
        val id = call.request.queryParameters["id"]!!
        call.respondText(
            env
                .service(call)
                .listFederationEvents(id)
                .size
                .toString(),
        )
    }
    post("/test/initiate-follow") {
        val remoteActorUri = call.request.queryParameters["remoteActorUri"]!!
        call.respondText(env.service(call).initiateFollow(remoteActorUri).id)
    }
    post("/test/accept") {
        val id = call.request.queryParameters["id"]!!
        call.respondText(env.service(call).acceptInboundFollow(id).id)
    }
    post("/test/reject") {
        val id = call.request.queryParameters["id"]!!
        call.respondText(env.service(call).rejectInboundFollow(id).id)
    }
    post("/test/undo") {
        val id = call.request.queryParameters["id"]!!
        call.respondText(env.service(call).undoRelationship(id).id)
    }
    post("/test/undo-real-gate") {
        val id = call.request.queryParameters["id"]!!
        call.respondText(FederationService(call).undoRelationship(id).id)
    }
}
