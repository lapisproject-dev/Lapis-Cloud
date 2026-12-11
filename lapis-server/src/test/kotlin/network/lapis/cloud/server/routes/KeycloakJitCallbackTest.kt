package network.lapis.cloud.server.routes

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.PlainJWT
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.KeycloakAccountLinkTable
import network.lapis.cloud.server.db.generated.KeycloakLoginAttemptTable
import network.lapis.cloud.server.db.generated.MemberStatusHistoryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OidcGuestLoginEventTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.federation.FederationKeyPairGenerator
import network.lapis.cloud.server.federation.OidcJwks
import network.lapis.cloud.server.federation.OidcJwt
import network.lapis.cloud.server.keycloak.KeycloakConfig
import network.lapis.cloud.server.keycloak.KeycloakDiscoveryDto
import network.lapis.cloud.server.keycloak.KeycloakExternalIdSync
import network.lapis.cloud.server.keycloak.KeycloakMemberProvisioner
import network.lapis.cloud.server.keycloak.KeycloakOidcMetadata
import network.lapis.cloud.server.keycloak.KeycloakProfileSync
import network.lapis.cloud.server.keycloak.RecordingProvisioningMailer
import network.lapis.cloud.server.keycloak.deleteMembersCompletely
import network.lapis.cloud.server.mail.MailProviderState
import network.lapis.cloud.server.member.EmailChangeFixture
import network.lapis.cloud.server.member.ExternalMemberIdConfig
import network.lapis.cloud.server.member.ExternalMemberIdStore
import network.lapis.cloud.server.member.KeycloakProvisioningNotifier
import network.lapis.cloud.server.member.configuredSmtp
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.SESSION_COOKIE_NAME
import network.lapis.cloud.server.security.SessionTokens
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.OidcLoginEventType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import java.util.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private const val ISSUER = "https://keycloak-jit-callback.example.org"
private const val CLIENT_ID = "lapis-cloud-jit-client"
private const val KID = "jit-kid-1"
private val TEST_JSON = Json { ignoreUnknownKeys = true }

/**
 * Welle V1.9.73 -- `GET /auth/keycloak/callback` with just-in-time provisioning and the profile sync, against a SIMULATED identity
 * provider (a MockEngine serving discovery, JWKS and the token endpoint; a real RSA key signs the ID tokens). NOT a test against
 * a real Keycloak. Every refusal case asserts that no member was created.
 */
class KeycloakJitCallbackTest :
    FunSpec({
        val fixture = EmailChangeFixture()
        val provisionedIds = mutableListOf<Uuid>()
        val keyPair = FederationKeyPairGenerator.generate()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterSpec {
            val all = provisionedIds + fixture.createdMemberIds
            transaction {
                SessionTable.deleteWhere { SessionTable.memberId inList all }
                KeycloakAccountLinkTable.deleteWhere { KeycloakAccountLinkTable.memberId inList all }
            }
            deleteMembersCompletely(provisionedIds)
            fixture.cleanUp()
        }

        fun config(
            autoProvision: Boolean = true,
            ratePerHour: Int? = null,
            syncProfile: Boolean = false,
            group: String? = "apolda",
            requireVerifiedEmail: Boolean = true,
            requireVerifiedName: Boolean = false,
        ): KeycloakConfig {
            val env =
                buildMap {
                    put(KeycloakConfig.ENV_ENABLED, "true")
                    put(KeycloakConfig.ENV_ISSUER_URL, ISSUER)
                    put(KeycloakConfig.ENV_CLIENT_ID, CLIENT_ID)
                    put(KeycloakConfig.ENV_CLIENT_SECRET, "test-client-secret")
                    put(KeycloakConfig.ENV_AUTO_PROVISION, autoProvision.toString())
                    put(KeycloakConfig.ENV_SYNC_PROFILE, syncProfile.toString())
                    if (!requireVerifiedEmail) put(KeycloakConfig.ENV_REQUIRE_VERIFIED_EMAIL, "false")
                    if (group != null) put(KeycloakConfig.ENV_PROVISION_GROUP, group)
                    if (requireVerifiedName) put(KeycloakConfig.ENV_REQUIRE_VERIFIED_NAME, "true")
                    put(KeycloakConfig.ENV_PROVISION_RATE_PER_HOUR, (ratePerHour ?: 500).toString())
                }
            return KeycloakConfig.load { env[it] }
        }

        fun metadata(config: KeycloakConfig): KeycloakOidcMetadata {
            val discovery =
                TEST_JSON.encodeToString(
                    KeycloakDiscoveryDto.serializer(),
                    KeycloakDiscoveryDto(
                        issuer = ISSUER,
                        authorization_endpoint = "$ISSUER/protocol/openid-connect/auth",
                        token_endpoint = "$ISSUER/protocol/openid-connect/token",
                        jwks_uri = "$ISSUER/protocol/openid-connect/certs",
                    ),
                )
            val jwks = OidcJwks.buildJwksJson(publicKeyPem = keyPair.publicKeyPem, kid = KID)
            val engine =
                MockEngine { request ->
                    when {
                        request.url.toString().endsWith("/.well-known/openid-configuration") ->
                            respond(discovery, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                        request.url.toString().endsWith("/protocol/openid-connect/certs") ->
                            respond(jwks, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                        else -> respondError(HttpStatusCode.NotFound)
                    }
                }
            return KeycloakOidcMetadata(config = config, httpClient = HttpClient(engine) { expectSuccess = false })
        }

        fun tokenClient(
            idToken: () -> String,
            accessToken: () -> String = { "unused-access-token" },
        ): () -> HttpClient =
            {
                HttpClient(
                    MockEngine { request ->
                        if (request.url.toString().endsWith("/protocol/openid-connect/token")) {
                            respond(
                                """{"access_token":"${accessToken()}","token_type":"Bearer","expires_in":300,"id_token":"${idToken()}","scope":"openid email profile"}""",
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        } else {
                            respondError(HttpStatusCode.NotFound)
                        }
                    },
                ) { expectSuccess = false }
            }

        data class Attempt(
            val state: String,
            val cookie: String,
        )

        fun createAttempt(nonce: String): Attempt {
            val state = SessionTokens.newRawToken()
            val binding = SessionTokens.newRawToken()
            val now = DbClock.nowLocalDateTime(TimeZone.UTC)
            transaction {
                KeycloakLoginAttemptTable.insert {
                    it[id] = Uuid.random()
                    it[stateHash] = SessionTokens.hash(state)
                    it[codeVerifier] = "test-code-verifier"
                    it[KeycloakLoginAttemptTable.nonce] = nonce
                    it[redirectUri] = "https://example.org/auth/keycloak/callback"
                    it[createdAt] = now
                    it[expiresAt] = (now.toInstant(TimeZone.UTC) + 10.minutes).toLocalDateTime(TimeZone.UTC)
                    it[consumedAt] = null
                    it[browserBindingHash] = SessionTokens.hash(binding)
                }
            }
            return Attempt(state = state, cookie = binding)
        }

        fun claims(
            email: String,
            nonce: String,
            subject: String = "kc-sub-${Uuid.random()}",
            name: String? = "Erika Muster",
            groups: Any? = listOf("apolda"),
            emailVerified: Boolean = true,
            audience: String = CLIENT_ID,
            issuer: String = ISSUER,
            expiresInMinutes: Long = 10,
            extra: Map<String, Any?> = emptyMap(),
        ): JWTClaimsSet {
            val now = Clock.System.now()
            val builder =
                JWTClaimsSet
                    .Builder()
                    .issuer(issuer)
                    .subject(subject)
                    .audience(audience)
                    .claim("email", email)
                    .claim("email_verified", emailVerified)
                    .claim("nonce", nonce)
                    .issueTime(OidcJwt.toJavaDate(now))
                    .expirationTime(OidcJwt.toJavaDate(now + expiresInMinutes.minutes))
            if (name != null) builder.claim("name", name)
            if (groups != null) builder.claim("groups", groups)
            extra.forEach { (k, v) -> builder.claim(k, v) }
            return builder.build()
        }

        fun sign(claims: JWTClaimsSet): String = OidcJwt.sign(claimsSet = claims, kid = KID, privateKeyPem = keyPair.privateKeyPem)

        fun existingMember(
            email: String,
            role: AccountRole = AccountRole.MEMBER,
        ): Uuid = fixture.member(email = email, role = role)

        fun linkRow(id: Uuid) =
            transaction { KeycloakAccountLinkTable.selectAll().where { KeycloakAccountLinkTable.memberId eq id }.singleOrNull() }

        fun events(
            memberId: Uuid? = null,
            type: OidcLoginEventType,
        ) = transaction {
            OidcGuestLoginEventTable
                .selectAll()
                .where { OidcGuestLoginEventTable.eventType eq type }
                .orderBy(OidcGuestLoginEventTable.occurredAt to SortOrder.DESC)
                .limit(50)
                .filter { memberId == null || it[OidcGuestLoginEventTable.memberId] == memberId }
        }

        fun hasSession(setCookies: List<String>) = setCookies.any { it.startsWith("$SESSION_COOKIE_NAME=") }

        fun linkMember(
            id: Uuid,
            subject: String,
        ) {
            val now = DbClock.nowLocalDateTime()
            transaction {
                KeycloakAccountLinkTable.insert {
                    it[KeycloakAccountLinkTable.id] = Uuid.random()
                    it[memberId] = id
                    it[keycloakIssuer] = ISSUER
                    it[keycloakSubject] = subject
                    it[linkedAt] = now
                    it[linkedBy] = null
                    it[lastLoginAt] = now
                }
            }
        }

        fun memberCount() = transaction { MemberTable.selectAll().count() }

        /** Drives one callback with the given ID token (a lambda, so a test can sign it after the app started). */
        fun callback(
            cfg: KeycloakConfig,
            nonce: String,
            idToken: () -> String,
            accessToken: () -> String = { "unused-access-token" },
            mailer: RecordingProvisioningMailer = RecordingProvisioningMailer(),
            smtp: MailProviderState = configuredSmtp(),
            withProvisioner: Boolean = true,
            withSync: Boolean = false,
            externalIdSync: KeycloakExternalIdSync? = null,
            block: suspend (status: HttpStatusCode, body: String, setCookies: List<String>) -> Unit,
        ) {
            testApplication {
                val notifier = KeycloakProvisioningNotifier(mailer = mailer, mailProviderState = smtp)
                application {
                    routing {
                        registerKeycloakAuthRoutes(
                            branding = TEST_AUTH_BRANDING,
                            baseUrl = "http://localhost",
                            config = cfg,
                            metadata = metadata(cfg),
                            startRateLimiter = LoginRateLimiter(),
                            tokenHttpClientFactory = tokenClient(idToken = idToken, accessToken = accessToken),
                            provisioner = if (withProvisioner) KeycloakMemberProvisioner(config = cfg, notifier = notifier) else null,
                            profileSync = if (withSync) KeycloakProfileSync(notifier = notifier) else null,
                            externalIdSync = externalIdSync,
                        )
                    }
                }
                val attempt = createAttempt(nonce)
                val noRedirect = createClient { followRedirects = false }
                val response =
                    noRedirect.get("/auth/keycloak/callback?state=${attempt.state}&code=whatever") {
                        header(HttpHeaders.Cookie, "$KEYCLOAK_LOGIN_BINDING_COOKIE_NAME=${attempt.cookie}")
                    }
                block(response.status, response.bodyAsText(), response.headers.getAll(HttpHeaders.SetCookie).orEmpty())
            }
        }

        fun trackNewMember(email: String): Uuid? {
            val id =
                transaction {
                    MemberTable
                        .selectAll()
                        .where { MemberTable.email eq email }
                        .singleOrNull()
                        ?.get(MemberTable.id)
                }
            if (id != null && id !in fixture.createdMemberIds) provisionedIds += id
            return id
        }

        fun assertRefused(
            email: String,
            nonce: String,
            token: () -> String,
            accessToken: () -> String = { "unused-access-token" },
            expectedStatus: HttpStatusCode = HttpStatusCode.Unauthorized,
            cfg: KeycloakConfig = config(),
        ) {
            val before = memberCount()
            callback(cfg = cfg, nonce = nonce, idToken = token, accessToken = accessToken) { status, _, setCookies ->
                status shouldBe expectedStatus
                hasSession(setCookies) shouldBe false
            }
            memberCount() shouldBe before
            transaction { MemberTable.selectAll().where { MemberTable.email eq email }.count() } shouldBe 0
        }

        test("end to end: a group member without a local member is created, logged in, and the events and the admin notice are written") {
            val admin = fixture.member(role = AccountRole.ADMIN)
            val board = fixture.member(role = AccountRole.BOARD)
            val email = "e2e-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val mailer = RecordingProvisioningMailer()
            callback(cfg = config(), nonce = nonce, idToken = { sign(claims(email = email, nonce = nonce)) }, mailer = mailer) {
                status,
                _,
                setCookies,
                ->
                status shouldBe HttpStatusCode.Found
                hasSession(setCookies) shouldBe true
            }
            val id = requireNotNull(trackNewMember(email))
            linkRow(id)!![KeycloakAccountLinkTable.keycloakIssuer] shouldBe ISSUER
            transaction { AccountTable.selectAll().where { AccountTable.memberId eq id }.single()[AccountTable.role] } shouldBe
                AccountRole.MEMBER
            transaction { MemberTable.selectAll().where { MemberTable.id eq id }.single()[MemberTable.status] } shouldBe MemberStatus.ACTIVE
            events(id, OidcLoginEventType.KEYCLOAK_LOGIN_SUCCESS).size shouldBe 1
            events(id, OidcLoginEventType.KEYCLOAK_LINK_CREATED).size shouldBe 1
            val recipients = mailer.provisioned.map { it.email }
            recipients shouldContain fixture.emailOf(admin)
            recipients shouldNotContain fixture.emailOf(board)
            transaction { SessionTable.selectAll().where { SessionTable.memberId eq id }.count() } shouldBe 1
        }

        test("a failing mailer or a missing SMTP configuration never blocks the login") {
            fixture.member(role = AccountRole.ADMIN)
            listOf<Pair<RecordingProvisioningMailer, MailProviderState>>(
                RecordingProvisioningMailer(failing = true) to configuredSmtp(),
                RecordingProvisioningMailer() to MailProviderState.NotConfigured,
            ).forEach { (mailer, smtp) ->
                val email = "mail-" + Uuid.random().toString().take(10) + "@example.org"
                val nonce = "n-${Uuid.random()}"
                callback(
                    cfg = config(),
                    nonce = nonce,
                    idToken = { sign(claims(email = email, nonce = nonce)) },
                    mailer = mailer,
                    smtp = smtp,
                ) {
                    status,
                    _,
                    _,
                    ->
                    status shouldBe HttpStatusCode.Found
                }
                (trackNewMember(email) != null) shouldBe true
            }
        }

        test("option off: exactly the old behaviour -- 401, the generic page, KEYCLOAK_LINK_MISS, no member") {
            val email = "off-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val before = memberCount()
            callback(
                cfg = config(autoProvision = false, group = null),
                nonce = nonce,
                idToken = { sign(claims(email = email, nonce = nonce)) },
            ) { status, body, _ ->
                status shouldBe HttpStatusCode.Unauthorized
                body shouldContain "Kein zugeordnetes Mitgliedskonto"
            }
            memberCount() shouldBe before
            events(type = OidcLoginEventType.KEYCLOAK_LINK_MISS).first()[OidcGuestLoginEventTable.reason] shouldBe "NO_MATCHING_MEMBER"
            events(type = OidcLoginEventType.KEYCLOAK_LOGIN_FAILED).first()[OidcGuestLoginEventTable.reason] shouldBe
                "LINK_NO_MATCHING_MEMBER"
        }

        test("without the group claim: refused, generic page (no hint about the group), LINK_MISS and PROVISION_GROUP_MISSING") {
            val email = "nogroup-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = config(),
                nonce = nonce,
                idToken = { sign(claims(email = email, nonce = nonce, groups = null)) },
            ) { status, body, _ ->
                status shouldBe HttpStatusCode.Unauthorized
                body shouldContain "Kein zugeordnetes Mitgliedskonto"
                body shouldNotContain "Gruppe"
                // V1.9.286: the same button as every other account refusal -- nothing reveals the group
                body shouldContain "href=\"http://localhost/auth/keycloak/start?konto=andere\" class=\"auth-primary\""
                body shouldContain ">Mit einem anderen Konto anmelden</a>"
            }
            transaction { MemberTable.selectAll().where { MemberTable.email eq email }.count() } shouldBe 0
            events(type = OidcLoginEventType.KEYCLOAK_LOGIN_FAILED).first()[OidcGuestLoginEventTable.reason] shouldBe
                "PROVISION_GROUP_MISSING"
            events(type = OidcLoginEventType.KEYCLOAK_LINK_MISS).first()[OidcGuestLoginEventTable.reason] shouldBe "NO_MATCHING_MEMBER"
        }

        test("the name page: a group member whose token carries no name gets the dedicated message and nothing is created") {
            val email = "noname-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = config(),
                nonce = nonce,
                idToken = { sign(claims(email = email, nonce = nonce, name = null)) },
            ) { status, body, _ ->
                status shouldBe HttpStatusCode.Unauthorized
                body shouldContain "enthält keinen Namen"
                body shouldContain "href=\"http://localhost/auth/keycloak/start?konto=andere\" class=\"auth-primary\""
            }
            transaction { MemberTable.selectAll().where { MemberTable.email eq email }.count() } shouldBe 0
        }

        test("the rate limit page, HTML-escaped, and nothing is created beyond the limit") {
            // earlier tests of this spec already created members through the provisioner: allow exactly ONE more
            val recent =
                transaction {
                    MemberStatusHistoryTable
                        .selectAll()
                        .where { MemberStatusHistoryTable.sourceKind eq "KEYCLOAK_JIT" }
                        .count()
                        .toInt()
                }
            val cfg = config(ratePerHour = recent + 1)
            val first = "rate1-" + Uuid.random().toString().take(10) + "@example.org"
            val second = "rate2-" + Uuid.random().toString().take(10) + "@example.org"
            val n1 = "n-${Uuid.random()}"
            val n2 = "n-${Uuid.random()}"
            callback(cfg = cfg, nonce = n1, idToken = { sign(claims(email = first, nonce = n1)) }) { status, _, _ ->
                status shouldBe HttpStatusCode.Found
            }
            trackNewMember(first)
            callback(cfg = cfg, nonce = n2, idToken = { sign(claims(email = second, nonce = n2)) }) { status, body, _ ->
                status shouldBe HttpStatusCode.Unauthorized
                body shouldContain "vorübergehend ausgelastet"
                body shouldNotContain "<script"
            }
            transaction { MemberTable.selectAll().where { MemberTable.email eq second }.count() } shouldBe 0
            events(type = OidcLoginEventType.KEYCLOAK_LOGIN_FAILED).first()[OidcGuestLoginEventTable.reason] shouldBe
                "PROVISION_RATE_LIMITED"
        }

        test("a member with the same address is linked, not duplicated (the existing member wins over the group)") {
            val email = "wins-" + Uuid.random().toString().take(10) + "@example.org"
            val id = existingMember(email)
            val nonce = "n-${Uuid.random()}"
            val before = memberCount()
            callback(cfg = config(), nonce = nonce, idToken = { sign(claims(email = email.uppercase(), nonce = nonce)) }) { status, _, _ ->
                status shouldBe HttpStatusCode.Found
            }
            memberCount() shouldBe before
            (linkRow(id) != null) shouldBe true
        }

        test("a hostile role claim in the token does not raise the role") {
            val email = "role-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = config(),
                nonce = nonce,
                idToken = {
                    sign(
                        claims(email = email, nonce = nonce, groups = listOf("admin", "apolda"), extra = mapOf("role" to "ADMIN")),
                    )
                },
            ) { status, _, _ -> status shouldBe HttpStatusCode.Found }
            val id = requireNotNull(trackNewMember(email))
            transaction { AccountTable.selectAll().where { AccountTable.memberId eq id }.single()[AccountTable.role] } shouldBe
                AccountRole.MEMBER
        }

        // ── V1.9.264: open mode (no group) ──

        test("open mode end to end: a token without any group claim creates a MEMBER and logs in") {
            val email = "open-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = config(group = null),
                nonce = nonce,
                idToken = { sign(claims(email = email, nonce = nonce, groups = null)) },
            ) { status, _, setCookies ->
                status shouldBe HttpStatusCode.Found
                hasSession(setCookies) shouldBe true
            }
            val id = requireNotNull(trackNewMember(email))
            transaction { AccountTable.selectAll().where { AccountTable.memberId eq id }.single()[AccountTable.role] } shouldBe
                AccountRole.MEMBER
            transaction { MemberTable.selectAll().where { MemberTable.id eq id }.single()[MemberTable.status] } shouldBe MemberStatus.ACTIVE
            events(id, OidcLoginEventType.KEYCLOAK_LOGIN_SUCCESS).size shouldBe 1
            events(id, OidcLoginEventType.KEYCLOAK_LINK_CREATED).size shouldBe 1
        }

        test("open mode: an unverified address is refused and nothing is created") {
            val email = "open-unv-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            assertRefused(
                email,
                nonce,
                token = { sign(claims(email = email, nonce = nonce, groups = null, emailVerified = false)) },
                cfg = config(group = null),
            )
        }

        test("open mode: unsigned, foreign-audience and foreign-issuer tokens still create nothing") {
            val cfg = config(group = null)
            var email = "open-none-" + Uuid.random().toString().take(10) + "@example.org"
            var nonce = "n-${Uuid.random()}"
            assertRefused(email, nonce, token = { PlainJWT(claims(email = email, nonce = nonce, groups = null)).serialize() }, cfg = cfg)
            email = "open-aud-" + Uuid.random().toString().take(10) + "@example.org"
            nonce = "n-${Uuid.random()}"
            assertRefused(
                email,
                nonce,
                token = { sign(claims(email = email, nonce = nonce, groups = null, audience = "some-other-client")) },
                cfg = cfg,
            )
            email = "open-iss-" + Uuid.random().toString().take(10) + "@example.org"
            nonce = "n-${Uuid.random()}"
            assertRefused(
                email,
                nonce,
                token = { sign(claims(email = email, nonce = nonce, groups = null, issuer = "https://evil.example.org")) },
                cfg = cfg,
            )
        }

        test("open mode: a hostile role claim does not raise the role") {
            val email = "open-role-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = config(group = null),
                nonce = nonce,
                idToken = { sign(claims(email = email, nonce = nonce, groups = null, extra = mapOf("role" to "ADMIN"))) },
            ) { status, _, _ -> status shouldBe HttpStatusCode.Found }
            val id = requireNotNull(trackNewMember(email))
            transaction { AccountTable.selectAll().where { AccountTable.memberId eq id }.single()[AccountTable.role] } shouldBe
                AccountRole.MEMBER
        }

        // ── forged or foreign tokens: the group is only trusted from a VERIFIED ID token ──

        test("an unsigned (alg=none) token carrying the group creates nothing") {
            val email = "none-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            assertRefused(email, nonce, token = { PlainJWT(claims(email = email, nonce = nonce)).serialize() })
        }

        test("a token whose payload was changed after signing (group inserted, old signature) creates nothing") {
            val email = "tamper-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val honest = sign(claims(email = email, nonce = nonce, groups = null)).split(".")
            val forgedPayload =
                Base64.getUrlEncoder().withoutPadding().encodeToString(claims(email = email, nonce = nonce).toString().toByteArray())
            assertRefused(email, nonce, token = { "${honest[0]}.$forgedPayload.${honest[2]}" })
        }

        test("a token for another audience, another issuer, a wrong nonce or already expired creates nothing") {
            fun refused(build: (String, String) -> JWTClaimsSet) {
                val email = "bad-" + Uuid.random().toString().take(10) + "@example.org"
                val nonce = "n-${Uuid.random()}"
                // the attempt stores `nonce`; the token may carry another one
                assertRefused(email, nonce, token = { sign(build(email, nonce)) })
            }
            refused { e, n -> claims(email = e, nonce = n, audience = "some-other-client") }
            refused { e, n -> claims(email = e, nonce = n, issuer = "https://evil.example.org") }
            refused { e, n -> claims(email = e, nonce = "not-$n") }
            refused { e, n -> claims(email = e, nonce = n, expiresInMinutes = -5) }
        }

        test("the group only in the ACCESS token (never decoded) creates nothing") {
            val email = "access-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val accessWithGroup = sign(claims(email = email, nonce = nonce))
            assertRefused(
                email,
                nonce,
                token = { sign(claims(email = email, nonce = nonce, groups = null)) },
                accessToken = { accessWithGroup },
            )
        }

        test("an unverified address in an otherwise valid group token creates nothing") {
            val email = "unverified-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            assertRefused(email, nonce, token = { sign(claims(email = email, nonce = nonce, emailVerified = false)) })
        }

        /** Runs [action] while every log event is captured (root logger, level ALL); appender and level are restored afterwards. */
        fun <T> captureLogs(action: () -> T): Pair<T, List<ILoggingEvent>> {
            val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
            val appender = ListAppender<ILoggingEvent>()
            appender.start()
            val previousLevel = root.level
            root.level = Level.ALL
            root.addAppender(appender)
            try {
                return action() to appender.list.toList()
            } finally {
                root.detachAppender(appender)
                root.level = previousLevel
            }
        }

        fun ILoggingEvent.text() = formattedMessage + " " + (throwableProxy?.message ?: "")

        val rejectedPrefix = "Keycloak callback rejected:"

        // ── Wabeo name claims and the optional name confirmation ──

        fun wabeoExtra(verified: Any?): Map<String, Any?> =
            buildMap {
                put("wabeo_id", "WABEO-CANARY-77")
                put("municipality_code", "03101000")
                put("address_is_verified", 1)
                put("first_name", "Erika")
                put("last_name", "Muster")
                if (verified != null) put("name_is_verified", verified)
            }

        test("Wabeo token (first_name/last_name, no name), confirmation not required: created, name correct, wabeo_id stored nowhere") {
            val email = "wabeo-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val subject = "wabeo-sub-${Uuid.random()}"
            callback(
                cfg = config(),
                nonce = nonce,
                idToken = { sign(claims(email = email, nonce = nonce, subject = subject, name = null, extra = wabeoExtra(1))) },
            ) { status, _, _ -> status shouldBe HttpStatusCode.Found }
            val id = requireNotNull(trackNewMember(email))
            val member = transaction { MemberTable.selectAll().where { MemberTable.id eq id }.single() }
            member[MemberTable.displayName] shouldBe "Erika Muster"
            (member[MemberTable.memberNumber] != null) shouldBe true
            linkRow(id)!![KeycloakAccountLinkTable.keycloakSubject] shouldBe subject
            val account = transaction { AccountTable.selectAll().where { AccountTable.memberId eq id }.single() }
            account[AccountTable.oidcSubject] shouldBe null
            val stored =
                listOf(member.toString(), account.toString(), linkRow(id).toString()).joinToString(" ")
            stored shouldNotContain "WABEO-CANARY-77"
        }

        test("confirmation required, name_is_verified=0: 401 with the dedicated page, one shape log line, audit reason, no values") {
            val email = "unconf-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val subject = "unconf-sub-${Uuid.random()}"
            var statusSeen: HttpStatusCode? = null
            var bodySeen = ""
            var cookiesSeen = emptyList<String>()
            val (_, logEvents) =
                captureLogs {
                    callback(
                        cfg = config(requireVerifiedName = true, group = null),
                        nonce = nonce,
                        idToken = { sign(claims(email = email, nonce = nonce, subject = subject, name = null, extra = wabeoExtra(0))) },
                    ) { status, body, cookies ->
                        statusSeen = status
                        bodySeen = body
                        cookiesSeen = cookies
                    }
                }
            statusSeen shouldBe HttpStatusCode.Unauthorized
            hasSession(cookiesSeen) shouldBe false
            bodySeen shouldContain "noch nicht bestätigt"
            bodySeen shouldContain "Erneut anmelden"
            bodySeen shouldContain "href=\"http://localhost/auth/keycloak/start\""
            bodySeen shouldNotContain "konto=andere"
            bodySeen shouldNotContain "WABEO-CANARY-77"
            bodySeen shouldNotContain "name_is_verified"
            transaction { MemberTable.selectAll().where { MemberTable.email eq email }.count() } shouldBe 0
            val lines = logEvents.map { it.text().trim() }.filter { it.startsWith(rejectedPrefix) }
            lines.size shouldBe 1
            Regex(
                "^Keycloak callback rejected: PROVISION_NAME_UNVERIFIED \\(subjectFingerprint=[0-9a-f]{16}\\) idTokenClaims=\\[.*] " +
                    "nameClaims=\\[name:absent, given_name:absent, family_name:absent, first_name:string-nonempty, " +
                    "last_name:string-nonempty, preferred_username:absent] groupClaim=not-configured verifiedNameClaim=number " +
                    "invalidClaimNames=0 omittedClaims=0$",
            ).matches(lines.single()) shouldBe true
            logEvents.forEach {
                val t = it.text().lowercase()
                t shouldNotContain email.lowercase()
                t shouldNotContain subject.lowercase()
                t shouldNotContain "wabeo-canary-77"
                t shouldNotContain "erika"
            }
            events(type = OidcLoginEventType.KEYCLOAK_LOGIN_FAILED).first()[OidcGuestLoginEventTable.reason] shouldBe
                "PROVISION_NAME_UNVERIFIED"
        }

        test("confirmation required: a JSON 1.0 (parsed as Double) is refused, a JSON 1 (Long) and true are accepted") {
            val cfg = config(requireVerifiedName = true, group = null)

            fun tryLogin(
                verified: Any,
                expected: HttpStatusCode,
            ) {
                val email = "num-" + Uuid.random().toString().take(10) + "@example.org"
                val nonce = "n-${Uuid.random()}"
                callback(
                    cfg = cfg,
                    nonce = nonce,
                    idToken = { sign(claims(email = email, nonce = nonce, name = null, extra = wabeoExtra(verified))) },
                ) { status, _, _ -> status shouldBe expected }
                if (expected == HttpStatusCode.Found) {
                    requireNotNull(trackNewMember(email))
                } else {
                    transaction { MemberTable.selectAll().where { MemberTable.email eq email }.count() } shouldBe 0
                }
            }
            tryLogin(1.0, HttpStatusCode.Unauthorized)
            tryLogin(1, HttpStatusCode.Found)
            tryLogin(true, HttpStatusCode.Found)
            tryLogin("true", HttpStatusCode.Found)
        }

        test("confirmation required: neither name nor confirmation stays NAME_MISSING") {
            val email = "nonameconf-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = config(requireVerifiedName = true),
                nonce = nonce,
                idToken = { sign(claims(email = email, nonce = nonce, name = null)) },
            ) { status, body, _ ->
                status shouldBe HttpStatusCode.Unauthorized
                body shouldContain "enthält keinen Namen"
            }
        }

        test("confirmation required: an already linked account and an email-matched member log in without the confirmation") {
            val email = "linkedconf-" + Uuid.random().toString().take(10) + "@example.org"
            val id = existingMember(email)
            linkMember(id, subject = "linkedconf-sub")
            val cfg = config(requireVerifiedName = true)
            val before = memberCount()
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = cfg,
                nonce = nonce,
                idToken = { sign(claims(email = email, nonce = nonce, subject = "linkedconf-sub", name = null, extra = wabeoExtra(0))) },
            ) { status, _, _ -> status shouldBe HttpStatusCode.Found }
            val email2 = "matchedconf-" + Uuid.random().toString().take(10) + "@example.org"
            val id2 = existingMember(email2)
            val nonce2 = "n-${Uuid.random()}"
            callback(
                cfg = cfg,
                nonce = nonce2,
                idToken = { sign(claims(email = email2, nonce = nonce2, name = null, extra = wabeoExtra(0))) },
            ) { status, _, _ -> status shouldBe HttpStatusCode.Found }
            memberCount() shouldBe before + 1 // only existingMember() of the second case, created before the callback
            (linkRow(id2) != null) shouldBe true
        }

        test("group removal later: a linked member still logs in without the claim (existing behaviour), and nothing is created") {
            val email = "keep-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = config(),
                nonce = nonce,
                idToken = { sign(claims(email = email, nonce = nonce, subject = "keep-sub")) },
            ) { status, _, _ ->
                status shouldBe HttpStatusCode.Found
            }
            val id = requireNotNull(trackNewMember(email))
            val nonce2 = "n-${Uuid.random()}"
            val before = memberCount()
            callback(
                cfg = config(),
                nonce = nonce2,
                idToken = { sign(claims(email = email, nonce = nonce2, subject = "keep-sub", groups = null)) },
            ) { status, _, _ -> status shouldBe HttpStatusCode.Found }
            memberCount() shouldBe before
            events(id, OidcLoginEventType.KEYCLOAK_LOGIN_SUCCESS).size shouldBe 2
        }

        // ── profile sync through the route ──

        test("profile sync on: a linked member's name and (verified, free) address follow the token; the session is the NEW one") {
            val oldMail = "sync-old-" + Uuid.random().toString().take(8) + "@example.org"
            val newMail = "sync-new-" + Uuid.random().toString().take(8) + "@example.org"
            val id = existingMember(oldMail)
            linkMember(id, "sync-sub")
            val nonce = "n-${Uuid.random()}"
            val mailer = RecordingProvisioningMailer()
            callback(
                cfg = config(syncProfile = true),
                nonce = nonce,
                idToken = {
                    sign(
                        claims(email = newMail, nonce = nonce, subject = "sync-sub", name = "Synchronisierter Name", groups = null),
                    )
                },
                mailer = mailer,
                withSync = true,
            ) { status, _, setCookies ->
                status shouldBe HttpStatusCode.Found
                hasSession(setCookies) shouldBe true
            }
            fixture.emailOf(id) shouldBe newMail
            transaction { MemberTable.selectAll().where { MemberTable.id eq id }.single()[MemberTable.displayName] } shouldBe
                "Synchronisierter Name"
            // the sync ran BEFORE the session was created, so exactly the fresh session of this login is alive
            fixture.liveSessions(id) shouldBe 1
            mailer.synced.single().email shouldBe oldMail
        }

        test("profile sync off: the same token changes nothing") {
            val oldMail = "nosync-old-" + Uuid.random().toString().take(8) + "@example.org"
            val id = existingMember(oldMail)
            linkMember(id, "nosync-sub")
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = config(syncProfile = false),
                nonce = nonce,
                idToken = {
                    sign(
                        claims(
                            email = "nosync-new-" + Uuid.random().toString().take(8) + "@example.org",
                            nonce = nonce,
                            subject = "nosync-sub",
                            name = "Anders",
                        ),
                    )
                },
                withSync = false,
            ) { status, _, _ -> status shouldBe HttpStatusCode.Found }
            fixture.emailOf(id) shouldBe oldMail
        }

        test("a sync that blows up never blocks the login") {
            val oldMail = "boom-" + Uuid.random().toString().take(8) + "@example.org"
            val id = existingMember(oldMail)
            linkMember(id, "boom-sub")
            val nonce = "n-${Uuid.random()}"
            // a notifier that throws on the warning to the OLD address must not matter
            callback(
                cfg = config(syncProfile = true),
                nonce = nonce,
                idToken = {
                    sign(
                        claims(
                            email = "boom-new-" + Uuid.random().toString().take(8) + "@example.org",
                            nonce = nonce,
                            subject = "boom-sub",
                        ),
                    )
                },
                mailer = RecordingProvisioningMailer(failing = true),
                withSync = true,
            ) { status, _, _ -> status shouldBe HttpStatusCode.Found }
            (fixture.emailOf(id) != oldMail) shouldBe true
        }

        test("external id sync on login: an existing linked member gets the claim; a sync that throws never blocks the login") {
            val idConfig = ExternalMemberIdConfig.forTest(source = "Wabeo", claim = "wabeo_id")
            val id = existingMember("extid-" + Uuid.random().toString().take(8) + "@example.org")
            linkMember(id, "extid-sub")
            val nonce = "n-${Uuid.random()}"
            callback(
                cfg = config(),
                nonce = nonce,
                idToken = {
                    sign(
                        claims(
                            email = "extid@example.org",
                            nonce = nonce,
                            subject = "extid-sub",
                            extra = mapOf("wabeo_id" to "WB-ROUTE-1"),
                        ),
                    )
                },
                externalIdSync = KeycloakExternalIdSync(idConfig),
            ) { status, _, setCookies ->
                status shouldBe HttpStatusCode.Found
                hasSession(setCookies) shouldBe true
            }
            transaction { MemberTable.selectAll().where { MemberTable.id eq id }.single()[MemberTable.externalMemberId] } shouldBe
                "WB-ROUTE-1"

            val failing =
                object : KeycloakExternalIdSync(idConfig) {
                    override fun syncOnLogin(
                        memberId: Uuid,
                        subject: String,
                        claims: JWTClaimsSet,
                    ): ExternalMemberIdStore.ClaimOutcome? = error("boom")
                }
            val nonce2 = "n-${Uuid.random()}"
            callback(
                cfg = config(),
                nonce = nonce2,
                idToken = { sign(claims(email = "extid@example.org", nonce = nonce2, subject = "extid-sub")) },
                externalIdSync = failing,
            ) { status, _, setCookies ->
                status shouldBe HttpStatusCode.Found
                hasSession(setCookies) shouldBe true
            }
        }

        test("V1.9.285 NAME_MISSING: the refusal log names the claims and types, never a value") {
            val canary = "CANARY-VALUE-123"
            val email = "$canary-" + Uuid.random().toString().take(8) + "@example.org"
            val subject = "kc-$canary-${Uuid.random()}"
            val nonce = "n-${Uuid.random()}"
            var statusSeen: HttpStatusCode? = null
            var bodySeen = ""
            val (_, events) =
                captureLogs {
                    callback(
                        cfg = config(),
                        nonce = nonce,
                        idToken = {
                            sign(
                                claims(
                                    email = email,
                                    nonce = nonce,
                                    subject = subject,
                                    name = "",
                                    extra =
                                        mapOf(
                                            "given_name" to 42,
                                            "family_name" to "\u200B",
                                            "preferred_username" to canary,
                                            "nested" to mapOf("CANARY-KEY-9" to canary),
                                            "list" to listOf(canary, mapOf("CANARY-KEY-9" to canary)),
                                        ),
                                ),
                            )
                        },
                    ) { status, body, _ ->
                        statusSeen = status
                        bodySeen = body
                    }
                }
            statusSeen shouldBe HttpStatusCode.Unauthorized
            bodySeen shouldContain "enthält keinen Namen"
            val lines = events.map { it.text().trim() }.filter { it.startsWith(rejectedPrefix) }
            lines.size shouldBe 1
            Regex(
                "^Keycloak callback rejected: PROVISION_NAME_MISSING \\(subjectFingerprint=[0-9a-f]{16}\\) idTokenClaims=\\[.*] " +
                    "nameClaims=\\[name:string-empty, given_name:wrong-type:number, family_name:string-sanitizes-to-empty, " +
                    "first_name:absent, last_name:absent, preferred_username:string-nonempty] groupClaim=array invalidClaimNames=0 omittedClaims=0$",
            ).matches(lines.single()) shouldBe true
            lines.single() shouldContain "nested:object"
            lines.single() shouldContain "list:array"
            events.forEach {
                val t = it.text().lowercase()
                t shouldNotContain "canary"
                t shouldNotContain email.lowercase()
                t shouldNotContain subject.lowercase()
                t shouldNotContain "apolda"
            }
            events(type = OidcLoginEventType.KEYCLOAK_LOGIN_FAILED).first()[OidcGuestLoginEventTable.reason] shouldBe
                "PROVISION_NAME_MISSING"
        }

        test("V1.9.285 EMAIL_NOT_VERIFIED: a string-typed email_verified is visible as email_verified:string") {
            val email = "strverified-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val (_, events) =
                captureLogs {
                    // the provisioner's own check is reached only when the linker does not refuse first (REQUIRE_VERIFIED_EMAIL=false)
                    callback(
                        cfg = config(requireVerifiedEmail = false),
                        nonce = nonce,
                        idToken = { sign(claims(email = email, nonce = nonce, extra = mapOf("email_verified" to "true"))) },
                    ) { status, _, _ -> status shouldBe HttpStatusCode.Unauthorized }
                }
            val line = events.map { it.text().trim() }.single { it.startsWith(rejectedPrefix) }
            line shouldContain "PROVISION_EMAIL_NOT_VERIFIED"
            line shouldContain "email_verified:string"
            transaction { MemberTable.selectAll().where { MemberTable.email eq email }.count() } shouldBe 0
        }

        test("V1.9.285 GROUP_MISSING: the line says groupClaim=absent and names no group") {
            val email = "grpmiss-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val (_, events) =
                captureLogs {
                    callback(
                        cfg = config(),
                        nonce = nonce,
                        idToken = { sign(claims(email = email, nonce = nonce, groups = null)) },
                    ) { status, _, _ -> status shouldBe HttpStatusCode.Unauthorized }
                }
            val line = events.map { it.text().trim() }.single { it.startsWith(rejectedPrefix) }
            line shouldContain "PROVISION_GROUP_MISSING"
            line shouldContain "groupClaim=absent"
            line shouldNotContain "apolda"
        }

        test("V1.9.285 reasons outside the set (GROUP_NO_MATCH, RATE_LIMITED) keep the old line byte for byte") {
            val email = "nomatch-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val exact = Regex("^Keycloak callback rejected: PROVISION_GROUP_NO_MATCH \\(subjectFingerprint=[0-9a-f]{16}\\)$")
            val (_, events) =
                captureLogs {
                    callback(
                        cfg = config(),
                        nonce = nonce,
                        idToken = { sign(claims(email = email, nonce = nonce, groups = listOf("other"))) },
                    ) { status, _, _ -> status shouldBe HttpStatusCode.Unauthorized }
                }
            exact.matches(events.map { it.text().trim() }.single { it.startsWith(rejectedPrefix) }) shouldBe true

            val recent =
                transaction {
                    MemberStatusHistoryTable
                        .selectAll()
                        .where { MemberStatusHistoryTable.sourceKind eq "KEYCLOAK_JIT" }
                        .count()
                        .toInt()
                }
            val cfg = config(ratePerHour = recent + 1)
            val first = "shape-rate1-" + Uuid.random().toString().take(10) + "@example.org"
            val second = "shape-rate2-" + Uuid.random().toString().take(10) + "@example.org"
            val n1 = "n-${Uuid.random()}"
            val n2 = "n-${Uuid.random()}"
            callback(cfg = cfg, nonce = n1, idToken = { sign(claims(email = first, nonce = n1)) }) { status, _, _ ->
                status shouldBe HttpStatusCode.Found
            }
            trackNewMember(first)
            val (_, rateEvents) =
                captureLogs {
                    callback(cfg = cfg, nonce = n2, idToken = { sign(claims(email = second, nonce = n2)) }) { status, _, _ ->
                        status shouldBe HttpStatusCode.Unauthorized
                    }
                }
            Regex("^Keycloak callback rejected: PROVISION_RATE_LIMITED \\(subjectFingerprint=[0-9a-f]{16}\\)$")
                .matches(rateEvents.map { it.text().trim() }.single { it.startsWith(rejectedPrefix) }) shouldBe true
        }

        test("V1.9.285 a successful login and an invalid token log no claims shape") {
            val email = "shape-ok-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce = "n-${Uuid.random()}"
            val (_, okEvents) =
                captureLogs {
                    callback(cfg = config(), nonce = nonce, idToken = { sign(claims(email = email, nonce = nonce)) }) { status, _, _ ->
                        status shouldBe HttpStatusCode.Found
                    }
                }
            trackNewMember(email)
            okEvents.none { it.text().contains("idTokenClaims") || it.text().contains("nameClaims") } shouldBe true
            okEvents.none { it.text().startsWith(rejectedPrefix) } shouldBe true

            val email2 = "shape-bad-" + Uuid.random().toString().take(10) + "@example.org"
            val nonce2 = "n-${Uuid.random()}"
            val (_, badEvents) =
                captureLogs {
                    callback(
                        cfg = config(),
                        nonce = nonce2,
                        idToken = { sign(claims(email = email2, nonce = nonce2, audience = "someone-else")) },
                    ) { status, _, _ -> status shouldBe HttpStatusCode.Unauthorized }
                }
            badEvents.none { it.text().contains("idTokenClaims") } shouldBe true
        }
    })
