package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberStatusHistoryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OidcGuestProfileTable
import network.lapis.cloud.server.db.generated.RegionalChapterOfficerTable
import network.lapis.cloud.server.db.generated.RegionalChapterTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.federation.OidcGuestClaims
import network.lapis.cloud.server.federation.OidcGuestMemberStore
import network.lapis.cloud.server.governance.series.MeetingSeriesSwitch
import network.lapis.cloud.server.keycloak.KeycloakConfig
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.security.PasswordHasher
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.InvalidPasswordException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import network.lapis.cloud.shared.rpc.WeakPasswordException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private const val INITIAL_PASSWORD = "initial-strong-password-1"

/** V1.7.2 sub-wave 2a -- a fully `isOperational` [KeycloakConfig], same helper shape as [KeycloakConfigTest]'s own `operational()`. */
private fun keycloakEnabledConfig(): KeycloakConfig {
    val env =
        mapOf(
            KeycloakConfig.ENV_ENABLED to "true",
            KeycloakConfig.ENV_ISSUER_URL to "https://keycloak.example.org/realms/lapis",
            KeycloakConfig.ENV_CLIENT_ID to "lapis-cloud",
            KeycloakConfig.ENV_CLIENT_SECRET to "kc-very-secret-client-secret-123",
        )
    return KeycloakConfig.load { env[it] }
}

/**
 * Exercises [AuthService] end to end against real [SessionStore] sessions (not the trusted-header
 * fallback -- authenticated via `Authorization: Bearer <rawToken>`, see
 * [network.lapis.cloud.server.security.extractSessionToken]). Mirrors [PeerTransferServiceTest]'s
 * house style: fresh test members created per test, [afterSpec] hard-deletes everything created.
 */
class AuthServiceTest :
    FunSpec({
        val createdMemberIds = mutableListOf<Uuid>()
        // Welle V1.9.13 review-fix: getSessionInfo's regional-chapter-related fields coverage
        // gap tests below.
        val createdChapterIds = mutableListOf<Uuid>()

        beforeSpec { DatabaseConfig.connect() }

        afterSpec {
            cleanUpAuthServiceTestData(createdMemberIds)
            // Chapter cleanup AFTER member cleanup -- same FK ordering
            // [RegionalChapterServiceTest]'s own `afterSpec` documents.
            transaction { RegionalChapterTable.deleteWhere { id inList createdChapterIds } }
        }

        fun createChapterDirect(name: String = "AuthService-Chapter-${Uuid.random()}"): Uuid {
            val id = Uuid.random()
            transaction {
                RegionalChapterTable.insert {
                    it[RegionalChapterTable.id] = id
                    it[RegionalChapterTable.name] = name
                    it[nameKey] = name.lowercase()
                    it[createdAt] = DbClock.nowLocalDateTime()
                }
            }
            createdChapterIds += id
            return id
        }

        fun createTestMember(
            email: String,
            role: AccountRole = AccountRole.MEMBER,
        ): Uuid {
            val id = Uuid.random()
            transaction {
                MemberTable.insert {
                    it[MemberTable.id] = id
                    it[displayName] = "Auth-Service Testmitglied"
                    it[MemberTable.email] = email
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2026, 1, 1)
                    it[membershipTierId] = null
                }
                AccountTable.insert {
                    it[AccountTable.id] = Uuid.random()
                    it[memberId] = id
                    it.legacyAccountRole(role = role)
                    it[passwordHash] = PasswordHasher.hash(INITIAL_PASSWORD)
                }
            }
            createdMemberIds += id
            return id
        }

        fun storedPasswordHashOf(memberId: Uuid): String? =
            transaction {
                AccountTable.selectAll().where { AccountTable.memberId eq memberId }.single()[AccountTable.passwordHash]
            }

        test("changePassword: happy path replaces the hash, keeps the CALLER's session, revokes every OTHER session") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceTestRoutes() }
                }

                val member = createTestMember("auth-service-happy@example.org")
                val ownSession = SessionStore.createSession(member)
                val otherDeviceSession = SessionStore.createSession(member)

                val response =
                    client.post("/test/change-password") {
                        header("Authorization", "Bearer ${ownSession.rawToken}")
                        header("X-Current-Password", INITIAL_PASSWORD)
                        header("X-New-Password", "a-brand-new-strong-password-2")
                    }
                response.status shouldBe HttpStatusCode.OK

                PasswordHasher.verify(rawPassword = "a-brand-new-strong-password-2", storedHash = storedPasswordHashOf(member)) shouldBe
                    true
                PasswordHasher.verify(rawPassword = INITIAL_PASSWORD, storedHash = storedPasswordHashOf(member)) shouldBe false

                SessionStore.resolve(ownSession.rawToken).shouldNotBeNull()
                SessionStore.resolve(otherDeviceSession.rawToken).shouldBeNull()
            }
        }

        test("changePassword: wrong currentPassword is rejected, password and every session stay unchanged") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceTestRoutes() }
                }

                val member = createTestMember("auth-service-wrong-current@example.org")
                val session = SessionStore.createSession(member)
                val otherSession = SessionStore.createSession(member)
                val originalHash = storedPasswordHashOf(member)

                val response =
                    client.post("/test/change-password") {
                        header("Authorization", "Bearer ${session.rawToken}")
                        header("X-Current-Password", "definitely-the-wrong-password")
                        header("X-New-Password", "a-brand-new-strong-password-2")
                    }
                response.status shouldBe HttpStatusCode.Unauthorized

                storedPasswordHashOf(member) shouldBe originalHash
                SessionStore.resolve(session.rawToken).shouldNotBeNull()
                SessionStore.resolve(otherSession.rawToken).shouldNotBeNull()
            }
        }

        test("changePassword: a weak newPassword is rejected by PasswordPolicy, old password still works") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceTestRoutes() }
                }

                val member = createTestMember("auth-service-weak-new@example.org")
                val session = SessionStore.createSession(member)

                val response =
                    client.post("/test/change-password") {
                        header("Authorization", "Bearer ${session.rawToken}")
                        header("X-Current-Password", INITIAL_PASSWORD)
                        header("X-New-Password", "short")
                    }
                response.status shouldBe HttpStatusCode.BadRequest

                PasswordHasher.verify(rawPassword = INITIAL_PASSWORD, storedHash = storedPasswordHashOf(member)) shouldBe true
            }
        }

        test("changePassword: unauthenticated (no session token at all) is rejected") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceTestRoutes() }
                }

                val response =
                    client.post("/test/change-password") {
                        header("X-Current-Password", INITIAL_PASSWORD)
                        header("X-New-Password", "a-brand-new-strong-password-2")
                    }
                response.status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("getSessionInfo: reflects the resolved session's member/role, and a real, non-placeholder expiry") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceTestRoutes() }
                }

                val member = createTestMember("auth-service-whoami@example.org")
                val issued = SessionStore.createSession(member)

                val response = client.get("/test/session-info") { header("Authorization", "Bearer ${issued.rawToken}") }
                response.status shouldBe HttpStatusCode.OK
                val body = response.bodyAsText()
                body shouldStartWith "$member:MEMBER:${issued.expiresAt}:false:-:keycloakMode=false:regionalChaptersExist="
                // regionalChaptersExist itself is a GLOBAL flag over the whole shared test
                // database (see RegionalChapterServiceTest KDoc "Shared-database cleanup
                // discipline") -- not asserted here, only that THIS member (never assigned to
                // any chapter) has neither an ownRegionalChapter nor a chapterScope.
                body shouldContain ":ownRegionalChapter=-:chapterScope=-"
            }
        }

        // V0.8.4 Guest Badge -- regression guard for the leftJoin onto OidcGuestProfileTable: a
        // real, non-guest member must NOT accidentally pick up an unrelated homeserverUrl.
        test("getSessionInfo: a real (non-guest) member has isGuest=false and homeserverUrl=null") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceTestRoutes() }
                }

                val member = createTestMember("auth-service-non-guest@example.org")
                val issued = SessionStore.createSession(member)

                val response = client.get("/test/session-info") { header("Authorization", "Bearer ${issued.rawToken}") }
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldStartWith "$member:MEMBER:${issued.expiresAt}:false:-:keycloakMode=false:regionalChaptersExist="
                response.bodyAsText() shouldContain ":ownRegionalChapter=-:chapterScope=-"
            }
        }

        // V0.8.4 Guest Badge -- a genuine federated OIDC guest (V0.8.2 OidcGuestMemberStore) has
        // isGuest=true and its OidcGuestProfileTable.homeserverUrl surfaced verbatim.
        test("getSessionInfo: a GAST member has isGuest=true and homeserverUrl from OidcGuestProfileTable") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceTestRoutes() }
                }

                val issuer = "https://home-${Uuid.random()}.example"
                val subject = "guest-subject-${Uuid.random()}"
                val claims =
                    OidcGuestClaims(
                        issuer = issuer,
                        subject = subject,
                        name = "Session-Info Test Guest",
                        picture = null,
                        preferredUsername = "guest-session-info",
                        homeserverUrl = issuer,
                        membershipStatus = "AKTIV",
                    )
                val member = OidcGuestMemberStore.resolveOrCreateGuestMember(claims = claims, grantedScope = "openid profile_basic")
                createdMemberIds += member
                val issued = SessionStore.createSession(member)

                val response = client.get("/test/session-info") { header("Authorization", "Bearer ${issued.rawToken}") }
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldStartWith
                    "$member:MEMBER:${issued.expiresAt}:true:$issuer:keycloakMode=false:regionalChaptersExist="
                response.bodyAsText() shouldContain ":ownRegionalChapter=-:chapterScope=-"
            }
        }

        // V1.7.2 sub-wave 2a -- SessionInfoDto.keycloakMode / changePassword's Keycloak-mode gate.

        test("getSessionInfo: keycloakMode reflects keycloakConfig.enabled (false by default, true when Keycloak mode is on)") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing {
                        registerAuthServiceTestRoutes()
                        registerAuthServiceKeycloakModeTestRoutes()
                    }
                }

                val member = createTestMember("auth-service-keycloak-mode-off@example.org")
                val issued = SessionStore.createSession(member)

                val offResponse = client.get("/test/session-info") { header("Authorization", "Bearer ${issued.rawToken}") }
                offResponse.bodyAsText() shouldContain ":keycloakMode=false"

                val onResponse =
                    client.get("/test/session-info-keycloak-mode") { header("Authorization", "Bearer ${issued.rawToken}") }
                onResponse.bodyAsText() shouldContain ":keycloakMode=true"
            }
        }

        test("changePassword: Keycloak mode rejects a non-ADMIN caller with ConflictException, password stays unchanged") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceKeycloakModeTestRoutes() }
                }

                val member = createTestMember("auth-service-keycloak-mode-member@example.org", role = AccountRole.MEMBER)
                val session = SessionStore.createSession(member)
                val originalHash = storedPasswordHashOf(member)

                val response =
                    client.post("/test/change-password-keycloak-mode") {
                        header("Authorization", "Bearer ${session.rawToken}")
                        header("X-Current-Password", INITIAL_PASSWORD)
                        header("X-New-Password", "a-brand-new-strong-password-2")
                    }
                response.status shouldBe HttpStatusCode.Conflict
                storedPasswordHashOf(member) shouldBe originalHash
            }
        }

        test("changePassword: Keycloak mode still allows the emergency ADMIN local-password path") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceKeycloakModeTestRoutes() }
                }

                val admin = createTestMember("auth-service-keycloak-mode-admin@example.org", role = AccountRole.ADMIN)
                val session = SessionStore.createSession(admin)

                val response =
                    client.post("/test/change-password-keycloak-mode") {
                        header("Authorization", "Bearer ${session.rawToken}")
                        header("X-Current-Password", INITIAL_PASSWORD)
                        header("X-New-Password", "a-brand-new-strong-password-2")
                    }
                response.status shouldBe HttpStatusCode.OK
                PasswordHasher.verify(rawPassword = "a-brand-new-strong-password-2", storedHash = storedPasswordHashOf(admin)) shouldBe
                    true
            }
        }

        test("getSessionInfo: with requireExternalMemberId the voting right rests without an id and is back with one") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceVotingPolicyTestRoutes() }
                }

                val member = createTestMember("auth-service-voting-policy@example.org")
                transaction { MemberTable.update({ MemberTable.id eq member }) { it[votingRight] = true } }
                val issued = SessionStore.createSession(member)

                val without = client.get("/test/session-info-voting-policy") { header("Authorization", "Bearer ${issued.rawToken}") }
                without.bodyAsText() shouldBe "votingRight=false:suspended=true"

                transaction {
                    MemberTable.update({ MemberTable.id eq member }) {
                        it[externalMemberId] = "AUTH-VP-1"
                        it[externalMemberIdSource] = "Wabeo"
                    }
                }
                val with = client.get("/test/session-info-voting-policy") { header("Authorization", "Bearer ${issued.rawToken}") }
                with.bodyAsText() shouldBe "votingRight=true:suspended=false"
            }
        }

        test("getSessionInfo: meetingSeriesEnabled follows the instance switch for every caller") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceMeetingSeriesTestRoutes() }
                }

                val member = createTestMember("auth-service-meeting-series@example.org")
                val issued = SessionStore.createSession(member)
                val original = transaction { MeetingSeriesSwitch.load() }
                try {
                    transaction { MeetingSeriesSwitch.set(true) }
                    val on = client.get("/test/session-info-meeting-series") { header("Authorization", "Bearer ${issued.rawToken}") }
                    on.bodyAsText() shouldBe "meetingSeriesEnabled=true"

                    transaction { MeetingSeriesSwitch.set(false) }
                    val off = client.get("/test/session-info-meeting-series") { header("Authorization", "Bearer ${issued.rawToken}") }
                    off.bodyAsText() shouldBe "meetingSeriesEnabled=false"
                } finally {
                    transaction { MeetingSeriesSwitch.set(original) }
                }
            }
        }

        // ── Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" ─────────────────────────────
        // Review-fix test-coverage gap: getSessionInfo's regionalChaptersExist/ownRegionalChapter/
        // chapterScope fields had no test at all.

        test("getSessionInfo: regionalChaptersExist=true and ownRegionalChapter is populated once assigned to a chapter") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceTestRoutes() }
                }

                val chapter = createChapterDirect(name = "AuthService-Own-${Uuid.random()}")
                val member = createTestMember("auth-service-own-chapter-${Uuid.random()}@example.org")
                transaction { MemberTable.update({ MemberTable.id eq member }) { it[regionalChapterId] = chapter } }
                val issued = SessionStore.createSession(member)

                val response = client.get("/test/session-info") { header("Authorization", "Bearer ${issued.rawToken}") }
                response.status shouldBe HttpStatusCode.OK
                val body = response.bodyAsText()
                body shouldContain ":regionalChaptersExist=true:"
                body shouldContain ":ownRegionalChapter=$chapter:"
                // Assigned to a chapter but holding NO officer grant -- chapterScope (the
                // memberVisibility-derived narrowing) stays empty, distinct from ownRegionalChapter
                // (the member's OWN assignment, unrelated to whether they administer anyone).
                body shouldContain ":chapterScope=-"
            }
        }

        test("getSessionInfo: chapterScope is populated ONLY for a member holding an ACTIVE officer grant for their OWN chapter") {
            testApplication {
                application {
                    install(StatusPages) { installAuthServiceExceptionHandlers() }
                    routing { registerAuthServiceTestRoutes() }
                }

                val chapter = createChapterDirect(name = "AuthService-Scope-${Uuid.random()}")
                val officer = createTestMember("auth-service-officer-scope-${Uuid.random()}@example.org")
                transaction { MemberTable.update({ MemberTable.id eq officer }) { it[regionalChapterId] = chapter } }
                transaction {
                    RegionalChapterOfficerTable.insert {
                        it[id] = Uuid.random()
                        it[memberId] = officer
                        it[regionalChapterId] = chapter
                        it[grantedAt] = DbClock.nowLocalDateTime()
                        it[grantedByMemberId] = null
                        it[revokedAt] = null
                        it[activeForMemberId] = officer
                    }
                }
                val issued = SessionStore.createSession(officer)

                val response = client.get("/test/session-info") { header("Authorization", "Bearer ${issued.rawToken}") }
                response.status shouldBe HttpStatusCode.OK
                val body = response.bodyAsText()
                body shouldContain ":ownRegionalChapter=$chapter:"
                body shouldContain ":chapterScope=$chapter:"
            }
        }
    })

private fun cleanUpAuthServiceTestData(memberIds: List<Uuid>) {
    if (memberIds.isEmpty()) return
    transaction {
        OidcGuestProfileTable.deleteWhere { OidcGuestProfileTable.memberId inList memberIds }
        SessionTable.deleteWhere { SessionTable.memberId inList memberIds }
        // Welle V1.9.13 review-fix: an officer grant/chapter assignment blocks a member's own
        // deletion below (FK) unless cleared first -- same ordering
        // [RegionalChapterServiceTest]'s own `afterSpec` KDoc documents.
        RegionalChapterOfficerTable.deleteWhere { RegionalChapterOfficerTable.memberId inList memberIds }
        MemberTable.update({ MemberTable.id inList memberIds }) { it[regionalChapterId] = null }
        AccountTable.deleteWhere { AccountTable.memberId inList memberIds }
        MemberStatusHistoryTable.deleteWhere { MemberStatusHistoryTable.memberId inList memberIds }
        MemberTable.deleteWhere { MemberTable.id inList memberIds }
    }
}

private fun StatusPagesConfig.installAuthServiceExceptionHandlers() {
    exception<UnauthenticatedException> { call, cause ->
        call.respondText(cause.message, status = HttpStatusCode.Unauthorized)
    }
    exception<InvalidPasswordException> { call, cause ->
        call.respondText(cause.message, status = HttpStatusCode.Unauthorized)
    }
    exception<WeakPasswordException> { call, cause ->
        call.respondText(cause.message, status = HttpStatusCode.BadRequest)
    }
    // V1.7.2 sub-wave 2a -- changePassword's Keycloak-mode rejection.
    exception<ConflictException> { call, cause ->
        call.respondText(cause.message, status = HttpStatusCode.Conflict)
    }
}

private fun Route.registerAuthServiceTestRoutes() {
    post("/test/change-password") {
        val currentPassword = call.request.headers["X-Current-Password"] ?: ""
        val newPassword = call.request.headers["X-New-Password"] ?: ""
        AuthService(call = call).changePassword(currentPassword = currentPassword, newPassword = newPassword)
        call.respondText("OK")
    }
    get("/test/session-info") {
        val info = AuthService(call = call).getSessionInfo()
        call.respondText(
            "${info.memberId}:${info.role}:${info.expiresAt}:${info.isGuest}:${info.homeserverUrl ?: "-"}:" +
                "keycloakMode=${info.keycloakMode}:regionalChaptersExist=${info.regionalChaptersExist}:" +
                "ownRegionalChapter=${info.ownRegionalChapter?.let { "${it.id}:${it.name}" } ?: "-"}:" +
                "chapterScope=${info.chapterScope?.let { "${it.id}:${it.name}" } ?: "-"}",
        )
    }
}

/** V1.7.2 sub-wave 2a -- same two RPC methods, but this [AuthService] is constructed with an `isOperational` [keycloakEnabledConfig]. */
private fun Route.registerAuthServiceKeycloakModeTestRoutes() {
    post("/test/change-password-keycloak-mode") {
        val currentPassword = call.request.headers["X-Current-Password"] ?: ""
        val newPassword = call.request.headers["X-New-Password"] ?: ""
        AuthService(call = call, keycloakConfig = keycloakEnabledConfig())
            .changePassword(currentPassword = currentPassword, newPassword = newPassword)
        call.respondText("OK")
    }
    get("/test/session-info-keycloak-mode") {
        val info = AuthService(call = call, keycloakConfig = keycloakEnabledConfig()).getSessionInfo()
        call.respondText(
            "${info.memberId}:${info.role}:${info.expiresAt}:${info.isGuest}:${info.homeserverUrl ?: "-"}:" +
                "keycloakMode=${info.keycloakMode}",
        )
    }
}

/** V1.9.307 -- an [AuthService] built with an active external-id voting policy. */
private fun Route.registerAuthServiceVotingPolicyTestRoutes() {
    get("/test/session-info-voting-policy") {
        val info =
            AuthService(call = call, votingRightPolicy = VotingRightPolicy(requireExternalMemberId = true)).getSessionInfo()
        call.respondText("votingRight=${info.votingRight}:suspended=${info.votingSuspendedForMissingExternalId}")
    }
}

/** V1.9.373 -- the meeting-series switch as the session carries it. */
private fun Route.registerAuthServiceMeetingSeriesTestRoutes() {
    get("/test/session-info-meeting-series") {
        call.respondText("meetingSeriesEnabled=${AuthService(call = call).getSessionInfo().meetingSeriesEnabled}")
    }
}
