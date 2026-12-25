package network.lapis.cloud.server.routes

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.util.date.GMTDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.federation.OidcBackChannelLogoutNotifier
import network.lapis.cloud.server.keycloak.KeycloakConfig
import network.lapis.cloud.server.mail.PasswordResetMailer
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.server.security.BcryptGate
import network.lapis.cloud.server.security.FriendEmailVerificationTokenStore
import network.lapis.cloud.server.security.LoginEmailThrottle
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.PasswordHasher
import network.lapis.cloud.server.security.PasswordPolicy
import network.lapis.cloud.server.security.PasswordResetTokenStore
import network.lapis.cloud.server.security.SESSION_COOKIE_NAME
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.extractSessionToken
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.LoginMethod
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.rpc.WeakPasswordException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

private val logger = KotlinLogging.logger {}

/**
 * V1.9.389 (SEC-06) -- `true` iff the request declares `application/json`; otherwise answers `415` and returns `false`. A cross-site form
 * can send `text/plain` without a preflight, `application/json` always needs one.
 */
internal suspend fun requireJsonContentType(call: ApplicationCall): Boolean {
    val declared = call.request.headers[HttpHeaders.ContentType]
    val ok =
        declared != null &&
            runCatching { ContentType.parse(declared).withoutParameters().match(ContentType.Application.Json) }.getOrDefault(false)
    if (!ok) call.respondText("Content-Type must be application/json", status = HttpStatusCode.UnsupportedMediaType)
    return ok
}

@Serializable
data class LoginRequest(
    val email: String,
    val password: String,
)

@Serializable
data class LoginResponse(
    val memberId: String,
    val displayName: String,
    val role: AccountRole,
    /**
     * V1.5.1 Mobile App -- the exact same raw token also delivered as the `lapis_session` cookie
     * on this same response (`issued.rawToken` below). No additional token is minted and no
     * additional security surface is opened: the value is already present in this response
     * either way. A native client that does not want to deal with a platform-specific cookie jar
     * can use this instead, via `Authorization: Bearer <sessionToken>` -- see
     * [network.lapis.cloud.server.security.extractSessionToken] KDoc, which already supports
     * both transports.
     */
    val sessionToken: String,
)

@Serializable
data class PasswordResetRequestRequest(
    val email: String,
)

@Serializable
data class PasswordResetConfirmRequest(
    val token: String,
    val newPassword: String,
)

@Serializable
data class FriendEmailVerifyRequest(
    val token: String,
)

/**
 * Public login/logout HTTP endpoints (V0.7.1 Authentifizierung) — deliberately outside the Kilua
 * RPC layer, mounted BEFORE any authentication is required, the exact opposite of every RPC
 * service (which resolves the caller via `resolveCurrentMember` as its first step). See
 * [network.lapis.cloud.shared.rpc.IAuthService] KDoc for the full rationale.
 *
 * **Account-enumeration hardening**: an unknown email, a known email with the wrong password, AND
 * a known email whose `account.password_hash` is still `NULL` (a seeded-but-never-logged-in
 * account) all produce the IDENTICAL `401 Unauthorized` response — same status code, same body
 * text (`"Invalid credentials"`), computed via [PasswordHasher.verify]'s own timing-uniform
 * `storedHash == null` handling (see that function's KDoc). A caller can never learn from this
 * endpoint's response whether a given email is registered at all.
 *
 * **Session-fixation**: every successful login always calls [SessionStore.createSession] for a
 * BRAND-NEW token — an existing `lapis_session` cookie value the client happened to send along is
 * never read or reused as the new session's identity; the response simply overwrites it.
 *
 * **Cookie transport**: `HttpOnly` (no JS access, XSS-hardening) + `Secure` (gated by
 * [cookieSecure] — `true` by default, disable ONLY for local plaintext-HTTP dev) + `SameSite=Strict`
 * (CSRF-hardening; Ktor's [Cookie] has no dedicated field for this attribute, so it travels via
 * [Cookie.extensions] — see `io.ktor.http.Cookie` source). `SameSite=Strict` is this wave's
 * INTERIM CSRF control — a real double-submit CSRF token is deferred to the V0.7.3 UI wave (it
 * needs client-side changes this backend-only wave does not make); modern browsers already refuse
 * to attach a `SameSite=Strict` cookie to a cross-site request, which covers the classic CSRF
 * attack shape (forged cross-origin form/fetch) even without a token.
 *
 * **V0.7.2 login gate** (V0.11.0: gate expressed as [MemberStatusSets.LOGIN_BLOCKED] rather than an
 * inline `setOf`): [MemberStatus.WITHDRAWN]/[MemberStatus.REJECTED] accounts are rejected with the
 * SAME generic `401 Invalid credentials` response as a wrong password -- no separate status code
 * or message, so a caller can never learn from this endpoint whether an email belongs to a
 * departed/rejected identity versus simply not existing. [MemberStatus.APPLICATION] (an applicant
 * checking on their still-pending status), [MemberStatus.GUEST] (a federated OIDC guest -- reaches
 * this endpoint only if it ever sets a local password, currently not offered but not excluded here
 * on principle), and [MemberStatus.FRIEND] (V0.11.0 self-registered account -- MUST be able to log
 * in, that is the entire point of self-registration) may all still log in.
 *
 * **V0.7.2 password reset**: `/api/auth/password-reset/request`/`/api/auth/password-reset/confirm`
 * live here, not in `network.lapis.cloud.shared.rpc.IRegistrationService`, for the exact same
 * "reachable before any session exists" reason login/logout do (see
 * [network.lapis.cloud.shared.rpc.IAuthService] KDoc). See
 * [network.lapis.cloud.server.security.PasswordResetTokenStore] KDoc for the token-mechanics
 * contract and [network.lapis.cloud.server.mail.PasswordResetMailer] KDoc for the delivery story
 * (V1.2.3: real SMTP transport whenever configured, an honest disclosed non-op otherwise).
 * `/request` always returns the IDENTICAL response whether or not
 * [PasswordResetRequestRequest.email] is registered (same account-enumeration posture as
 * `/api/auth/login`).
 */
internal fun Route.registerAuthRoutes(
    rateLimiter: LoginRateLimiter,
    cookieSecure: Boolean,
    passwordResetRateLimiter: LoginRateLimiter,
    passwordResetMailer: PasswordResetMailer,
    /**
     * V0.11.0 FRIEND self-registration -- throttles `/api/auth/friend/verify-email`. A SEPARATE
     * instance from [passwordResetRateLimiter]/[rateLimiter], and -- unlike
     * `/api/auth/password-reset/confirm`, which has NO throttle at all (a pre-existing gap this new
     * endpoint deliberately does not copy) -- this endpoint IS throttled from day one, keyed by IP
     * only (the endpoint is unauthenticated and the token itself is the only identity involved).
     */
    friendEmailVerifyRateLimiter: LoginRateLimiter,
    /**
     * V1.7.1b "Keycloak als externe Benutzerverwaltung" -- when [KeycloakConfig.enabled], this
     * instance is fully in Keycloak mode (see [KeycloakConfig.isOperational]/
     * `KeycloakStartupCheck`, which fail the process at startup rather than ever leave `enabled`
     * true with an incomplete configuration -- so by the time a request reaches here, `enabled`
     * already implies operational). Defaults to [KeycloakConfig.load] so every pre-existing call
     * site (this codebase's own tests included) keeps compiling unchanged with Keycloak off.
     */
    keycloakConfig: KeycloakConfig = KeycloakConfig.load(),
    /** V1.9.389 (SEC-05) -- per-email token bucket for the login endpoint. */
    emailThrottle: LoginEmailThrottle = LoginEmailThrottle(),
    /** V1.9.389 (SEC-05) -- caps concurrent bcrypt verifications. */
    bcryptGate: BcryptGate = BcryptGate(),
    /** Test seam: counts or stubs the bcrypt comparison. */
    passwordVerifier: (String, String?) -> Boolean = { raw, stored -> PasswordHasher.verify(rawPassword = raw, storedHash = stored) },
) {
    post("/api/auth/login") {
        // V1.9.389 (SEC-06): a cross-site form POST can only send text/plain (or form encodings) without a CORS preflight.
        if (!requireJsonContentType(call)) return@post
        val request =
            runCatching { Json.decodeFromString(LoginRequest.serializer(), call.receiveText()) }.getOrNull()
        if (request == null || request.email.isBlank() || request.password.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, "email and password are required")
            return@post
        }

        val normalizedEmail = request.email.trim().lowercase()
        val emailKey = "email:$normalizedEmail"
        // V1.9.389 (SEC-05): atomic reservations BEFORE any bcrypt work. The IP key uses the same /64 normalization as the other limiters.
        val ipKey = "login-" + rateLimitKeyFor(remoteHost = call.request.origin.remoteHost)
        if (!rateLimiter.tryAcquire(ipKey)) {
            call.respondText("Too many failed login attempts -- try again later", status = HttpStatusCode.TooManyRequests)
            return@post
        }
        when (val take = emailThrottle.tryTake(emailKey)) {
            is LoginEmailThrottle.Take.Wait -> {
                rateLimiter.release(ipKey)
                call.response.headers.append(
                    HttpHeaders.RetryAfter,
                    take.retryAfter.inWholeSeconds
                        .coerceAtLeast(1)
                        .toString(),
                )
                call.respondText("Too many failed login attempts -- try again later", status = HttpStatusCode.TooManyRequests)
                return@post
            }
            LoginEmailThrottle.Take.Allowed -> Unit
        }

        val accountRow =
            transaction {
                (MemberTable innerJoin AccountTable)
                    .selectAll()
                    .where { MemberTable.email.lowerCase() eq normalizedEmail }
                    .singleOrNull()
            }

        // See class KDoc "Account-enumeration hardening" -- PasswordHasher.verify always runs a
        // real bcrypt comparison (against a fixed dummy hash if accountRow/passwordHash is null),
        // never short-circuits, so every rejection reason below takes the same code path.
        val storedHash = accountRow?.get(AccountTable.passwordHash)
        // V1.9.389: bounded concurrency; the dummy-hash comparison for an unknown account runs through the same gate (same timing shape).
        val passwordOk =
            bcryptGate.withPermitOrNull { passwordVerifier(request.password, storedHash) }
        if (passwordOk == null) {
            rateLimiter.release(ipKey)
            emailThrottle.refund(emailKey)
            call.response.headers.append(HttpHeaders.RetryAfter, "2")
            call.respondText("The server is busy, please retry shortly.", status = HttpStatusCode.ServiceUnavailable)
            return@post
        }
        // V0.7.2 login gate -- see class KDoc "V0.7.2 login gate". Checked only AFTER a correct
        // password, so a wrong-password attempt against a departed/rejected account still takes
        // the exact same passwordOk==false path as any other wrong password (no extra branch that
        // could leak status via response timing).
        val statusBlocksLogin = accountRow?.get(MemberTable.status) in MemberStatusSets.LOGIN_BLOCKED
        // V1.7.1b Keycloak mode -- see [keycloakConfig] KDoc + the vault spec decision 3
        // ("emergency login for admins remains"). Folded into the SAME combined rejection branch
        // as passwordOk/statusBlocksLogin above (not a separate early return) so the response
        // shape/timing here stays identical regardless of WHY a caller is rejected -- a separate
        // branch would reopen the exact login-oracle (which emails belong to admin accounts) the
        // class KDoc "Account-enumeration hardening" already closes for the password/status
        // cases. Only an ADMIN account may still use this internal password login while Keycloak
        // is the instance's login mode, and only while the operator has not explicitly disabled
        // the emergency fallback (KeycloakConfig.emergencyAdminLoginEnabled).
        val keycloakBlocksLogin =
            keycloakConfig.enabled &&
                (accountRow?.let { AccountRights.effectiveRole(it) } != AccountRole.ADMIN || !keycloakConfig.emergencyAdminLoginEnabled)
        if (accountRow == null || !passwordOk || statusBlocksLogin || keycloakBlocksLogin) {
            // Both reservations stay counted as a failure.
            call.respondText("Invalid credentials", status = HttpStatusCode.Unauthorized)
            return@post
        }

        // V1.9.389: the account's own throttle is refilled, but only ONE ip slot is given back -- a reset would let an attacker who owns
        // an account wipe their IP counter with a successful login between spraying attempts.
        emailThrottle.reset(emailKey)
        rateLimiter.release(ipKey)

        val memberId = accountRow[MemberTable.id]
        val issued = SessionStore.createSession(memberId = memberId, loginMethod = LoginMethod.PASSWORD)
        call.response.cookies.append(
            Cookie(
                name = SESSION_COOKIE_NAME,
                value = issued.rawToken,
                encoding = CookieEncoding.URI_ENCODING,
                maxAge = SessionStore.SESSION_TTL.inWholeSeconds.toInt(),
                path = "/",
                secure = cookieSecure,
                httpOnly = true,
                extensions = mapOf("SameSite" to "Strict"),
            ),
        )
        call.respond(
            LoginResponse(
                memberId = memberId.toString(),
                displayName = accountRow[MemberTable.displayName],
                role = AccountRights.effectiveRole(accountRow),
                sessionToken = issued.rawToken,
            ),
        )
    }

    post("/api/auth/logout") {
        // V1.9.389 (SEC-06): JSON is required for cookie-authenticated logouts; a Bearer-only caller (mobile app) sends no body or type.
        if (!isBearerOnlyRequest(call) && !requireJsonContentType(call)) return@post
        // V1.5.1 Mobile App fix -- was `call.request.cookies[SESSION_COOKIE_NAME]` directly,
        // which silently ignored a caller authenticating via `Authorization: Bearer <token>`
        // only (no cookie at all, the mobile app's own transport -- see LoginResponse.sessionToken
        // KDoc). A mobile logout call would return 204 without ever resolving/revoking anything,
        // leaving the session live server-side. extractSessionToken already supports both
        // transports (cookie first, then Bearer) -- see its own KDoc.
        val rawToken = extractSessionToken(call)
        if (rawToken != null) {
            val resolved = SessionStore.resolve(rawToken)
            SessionStore.revoke(rawToken)
            // V0.8.2 OIDC-Gastzugang-Federation: best-effort courtesy notification to every RP
            // holding a live grant for this member (if this member went out as a guest elsewhere)
            // -- see OidcBackChannelLogoutNotifier KDoc "Deliberately awaited inline". This local
            // logout has already succeeded by this point (revoke() above), but despite the
            // `notifyAsync` name this call is awaited inline, not launched in the background --
            // it bounds this HTTP response's latency by federationHttpClient's per-target timeout
            // (a few seconds) times the number of live RP grants, sequentially. Not truly
            // fire-and-forget; see the KDoc for why no background-scope idiom exists here yet.
            if (resolved != null) {
                OidcBackChannelLogoutNotifier.notifyAsync(resolved.memberId)
            }
        }
        // Idempotent by design -- an absent/unknown/already-revoked cookie still yields 204, same
        // as a successful logout. See SessionStore.revoke KDoc.
        call.response.cookies.append(
            Cookie(
                name = SESSION_COOKIE_NAME,
                value = "",
                path = "/",
                secure = cookieSecure,
                httpOnly = true,
                maxAge = 0,
                expires = GMTDate.START,
                extensions = mapOf("SameSite" to "Strict"),
            ),
        )
        call.respond(HttpStatusCode.NoContent)
    }

    post("/api/auth/password-reset/request") {
        if (!requireJsonContentType(call)) return@post
        // V1.7.1b Keycloak mode -- password reset is meaningless once Keycloak owns non-admin
        // credentials, and leaving it live for admins-only would itself leak who is an admin (the
        // very enumeration leak this endpoint's "identical response either way" contract exists
        // to prevent). 404, not 400/403 -- no feature-existence leak either, same posture
        // KeycloakAuthRoutes' own /auth/keycloak/start takes when the feature is off.
        if (keycloakConfig.enabled) {
            call.respond(HttpStatusCode.NotFound)
            return@post
        }
        val request =
            runCatching { Json.decodeFromString(PasswordResetRequestRequest.serializer(), call.receiveText()) }.getOrNull()
        if (request == null || request.email.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, "email is required")
            return@post
        }

        val normalizedEmail = request.email.trim().lowercase()
        val emailKey = "email:$normalizedEmail"
        val ipKey = "ip:${call.request.origin.remoteHost}"
        if (!passwordResetRateLimiter.checkAllowed(emailKey) || !passwordResetRateLimiter.checkAllowed(ipKey)) {
            call.respondText("Too many requests -- try again later", status = HttpStatusCode.TooManyRequests)
            return@post
        }
        passwordResetRateLimiter.recordFailure(emailKey)
        passwordResetRateLimiter.recordFailure(ipKey)

        val accountRow =
            transaction {
                (MemberTable innerJoin AccountTable)
                    .selectAll()
                    .where { MemberTable.email.lowerCase() eq normalizedEmail }
                    .singleOrNull()
            }
        // See class KDoc "V0.7.2 password reset" -- IDENTICAL response whether or not the email
        // is registered. A token is only actually created/sent when accountRow != null.
        if (accountRow != null) {
            val rawToken = PasswordResetTokenStore.createToken(accountRow[MemberTable.id])
            // V1.2.3: runCatching, not a bare call -- a misbehaving PasswordResetMailer
            // implementation throwing here must NEVER change this endpoint's response (same
            // account-enumeration-hardening reasoning as MailDispatcher's own fire-and-forget
            // posture: this branch already only runs for a REGISTERED email, so any observable
            // difference -- including an exception turning into a 500 -- would itself be the
            // timing/response-shape leak this endpoint exists to prevent).
            runCatching { passwordResetMailer.send(email = normalizedEmail, rawToken = rawToken) }
                .onFailure { e -> logger.error { "passwordResetMailer.send threw: ${e::class.simpleName}" } }
        }
        call.respond(HttpStatusCode.OK, "If this email is registered, a password-reset link has been sent.")
    }

    post("/api/auth/password-reset/confirm") {
        if (!requireJsonContentType(call)) return@post
        // See "/api/auth/password-reset/request" above -- same gate.
        if (keycloakConfig.enabled) {
            call.respond(HttpStatusCode.NotFound)
            return@post
        }
        val request =
            runCatching { Json.decodeFromString(PasswordResetConfirmRequest.serializer(), call.receiveText()) }.getOrNull()
        if (request == null || request.token.isBlank() || request.newPassword.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, "token and newPassword are required")
            return@post
        }

        // Validate BEFORE actually consuming the token -- see PasswordResetTokenStore.peekMemberId
        // KDoc. A rejected newPassword must not burn an otherwise perfectly valid, unexpired
        // single-use token; the caller should be able to retry the SAME link with a stronger
        // password instead of being forced to request an entirely new reset email.
        val peekedMemberId = PasswordResetTokenStore.peekMemberId(request.token)
        if (peekedMemberId == null) {
            call.respondText("Invalid or expired token", status = HttpStatusCode.BadRequest)
            return@post
        }
        val email = transaction { MemberTable.selectAll().where { MemberTable.id eq peekedMemberId }.single()[MemberTable.email] }
        val validation = runCatching { PasswordPolicy.validate(newPassword = request.newPassword, email = email) }
        if (validation.isFailure) {
            val message = (validation.exceptionOrNull() as? WeakPasswordException)?.message ?: "Weak password"
            call.respondText(message, status = HttpStatusCode.BadRequest)
            return@post
        }

        // Now actually claim the token -- see PasswordResetTokenStore.consumeToken KDoc "Single-use,
        // atomically". A concurrent consumer could in principle have claimed it between the peek
        // above and this call; consumeToken is still the sole atomic authority and returns null in
        // that case.
        val memberId = PasswordResetTokenStore.consumeToken(request.token)
        if (memberId == null) {
            call.respondText("Invalid or expired token", status = HttpStatusCode.BadRequest)
            return@post
        }
        val newHash = PasswordHasher.hash(request.newPassword)
        transaction {
            AccountTable.update({ AccountTable.memberId eq memberId }) {
                it[passwordHash] = newHash
            }
        }
        // Every session is revoked -- a password reset means the OLD credential (and any session
        // established under it) is no longer trusted, same reasoning IAuthService.changePassword
        // KDoc gives for its own OTHER-session revocation, except here there is no "caller's own
        // current session" to preserve: the caller of THIS endpoint is unauthenticated by design.
        SessionStore.revokeAllForMember(memberId = memberId)
        call.respond(HttpStatusCode.NoContent)
    }

    /**
     * V0.11.0 FRIEND self-registration -- consumes an email-verification token issued by
     * [RegistrationService.registerFriend][network.lapis.cloud.server.rpc.RegistrationService.registerFriend]
     * and stamps [MemberTable.emailVerifiedAt]. Only meaningful once
     * `LAPIS_FRIEND_REQUIRE_EMAIL_VERIFICATION=true` is set (see [network.lapis.cloud.server.rpc.FriendRegistrationConfig]
     * KDoc) -- harmless to call before that (it still records a real, verified timestamp, just one
     * no gate currently checks). Rate-limited by IP -- see [friendEmailVerifyRateLimiter] KDoc.
     */
    post("/api/auth/friend/verify-email") {
        val request =
            runCatching { Json.decodeFromString(FriendEmailVerifyRequest.serializer(), call.receiveText()) }.getOrNull()
        if (request == null || request.token.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, "token is required")
            return@post
        }
        val ipKey = "ip:${call.request.origin.remoteHost}"
        if (!friendEmailVerifyRateLimiter.checkAllowed(ipKey)) {
            call.respondText("Too many requests -- try again later", status = HttpStatusCode.TooManyRequests)
            return@post
        }
        friendEmailVerifyRateLimiter.recordFailure(ipKey)

        val memberId = FriendEmailVerificationTokenStore.consumeToken(request.token)
        if (memberId == null) {
            call.respondText("Invalid or expired token", status = HttpStatusCode.BadRequest)
            return@post
        }
        friendEmailVerifyRateLimiter.reset(ipKey)
        val now = DbClock.nowLocalDateTime()
        transaction {
            MemberTable.update({ MemberTable.id eq memberId }) {
                it[emailVerifiedAt] = now
            }
        }
        call.respond(HttpStatusCode.NoContent)
    }
}
