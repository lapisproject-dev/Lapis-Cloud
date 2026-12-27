package network.lapis.cloud.server.routes

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.keycloak.KeycloakConfig
import network.lapis.cloud.server.mail.NoOpPrivateDataAccessMailer
import network.lapis.cloud.server.mail.PrivateDataAccessMailer
import network.lapis.cloud.server.mail.PrivateDataAccessNotice
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.PasswordHasher
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.SessionTokens
import network.lapis.cloud.server.security.StepUpGrants
import network.lapis.cloud.server.security.canonicalStepUpSubject
import network.lapis.cloud.server.security.extractSessionToken
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.domain.StepUpRequest
import network.lapis.cloud.shared.domain.requiresSubject
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.net.URI

private val logger = KotlinLogging.logger {}

/** The body of the 409 answer: this account cannot confirm with a password (no local password, or Keycloak without emergency login). */
internal const val STEP_UP_UNAVAILABLE = "STEP_UP_UNAVAILABLE"

/**
 * V1.9.388 -- `POST /api/auth/step-up`: the password confirmation before an export or restore of the backup, and (V1.9.403) before a
 * consequential federation / trust anchor action. ADMIN only, a real session
 * only (no test header, no API key, no Bearer of an API key), same-origin only, JSON only.
 *
 * Order: failure limiter (5 per 15 minutes and member) BEFORE bcrypt; the account is loaded by member id (never by an email from the
 * body); bcrypt always runs (a dummy hash when there is none), so the timing does not tell why a request is refused. The fifth wrong
 * password in a window audits the lock-out and tells every administrator by mail; the session stays.
 */
internal fun Route.registerStepUpRoutes(
    canonicalOrigin: String,
    failureLimiter: LoginRateLimiter = LoginRateLimiter(maxFailures = 5),
    grants: StepUpGrants = StepUpGrants.shared,
    keycloakConfig: KeycloakConfig = KeycloakConfig.load(),
    notifier: PrivateDataAccessMailer = NoOpPrivateDataAccessMailer,
) {
    val origin = runCatching { URI(canonicalOrigin) }.getOrNull()
    post("/api/auth/step-up") {
        if (!isStrictSameOriginFormPost(headers = call.request.headers, canonicalOrigin = origin)) {
            call.respond(HttpStatusCode.Forbidden)
            return@post
        }
        if (!call.request.contentType().match(ContentType.Application.Json)) {
            call.respond(HttpStatusCode.UnsupportedMediaType)
            return@post
        }
        // A real session only: the test-header fallback and API keys never get here (extractSessionToken refuses API keys).
        val rawToken = extractSessionToken(call)
        val current = rawToken?.let { SessionStore.resolve(it) }
        if (rawToken == null || current == null) {
            call.respond(HttpStatusCode.Unauthorized)
            return@post
        }
        if (current.role != AccountRole.ADMIN) {
            call.respond(HttpStatusCode.Forbidden)
            return@post
        }
        val request = runCatching { Json.decodeFromString(StepUpRequest.serializer(), call.receiveText()) }.getOrNull()
        if (request == null || request.password.isEmpty()) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        // V1.9.403: a purpose that concerns ONE object needs it (and no other may carry one); canonicalised BEFORE it is stored.
        val subject = request.subject?.let { canonicalStepUpSubject(purpose = request.purpose, subject = it) }
        if (request.purpose.requiresSubject() != (request.subject != null) || (request.subject != null && subject == null)) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val key = "stepup:${current.memberId}"
        if (!failureLimiter.tryAcquire(key)) {
            call.respondText("Too many failed attempts", status = HttpStatusCode.TooManyRequests)
            return@post
        }
        val accountRow =
            transaction { AccountTable.selectAll().where { AccountTable.memberId eq current.memberId }.singleOrNull() }
        val storedHash = accountRow?.get(AccountTable.passwordHash)
        val passwordOk = PasswordHasher.verify(rawPassword = request.password, storedHash = storedHash)
        val unavailable = storedHash == null || (keycloakConfig.enabled && !keycloakConfig.emergencyAdminLoginEnabled)
        if (unavailable) {
            failureLimiter.release(key)
            call.respondText(STEP_UP_UNAVAILABLE, status = HttpStatusCode.Conflict)
            return@post
        }
        if (!passwordOk) {
            if (!failureLimiter.checkAllowed(key)) lockedOut(memberId = current.memberId, purpose = request.purpose, notifier = notifier)
            call.respondText("Invalid credentials", status = HttpStatusCode.Unauthorized)
            return@post
        }
        failureLimiter.reset(key)
        val granted =
            grants.grant(
                sessionTokenHash = SessionTokens.hash(rawToken),
                memberId = current.memberId,
                purpose = request.purpose,
                subject = subject,
            )
        if (!granted) {
            call.respond(HttpStatusCode.ServiceUnavailable)
            return@post
        }
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respond(HttpStatusCode.NoContent)
    }
}

/** The fifth wrong password: one audit entry (no password information) and one mail to every administrator; never fails the request. */
private fun lockedOut(
    memberId: kotlin.uuid.Uuid,
    purpose: StepUpPurpose,
    notifier: PrivateDataAccessMailer,
) {
    runCatching {
        val (actorName, recipients) =
            transaction {
                val name = MemberTable.selectAll().where { MemberTable.id eq memberId }.single()[MemberTable.displayName]
                AuditLogRecorder.record(
                    actorMemberId = memberId,
                    actorRole = AccountRole.ADMIN,
                    entityType = AuditEntityType.ORGANIZATION_SETTINGS,
                    entityId = ORGANIZATION_SETTINGS_ID,
                    action = AuditAction.UPDATE,
                    before = null,
                    after = "{\"stepUpLockedOut\":true,\"purpose\":\"${purpose.name}\"}",
                )
                name to adminEmails()
            }
        recipients.forEach { address ->
            runCatching {
                notifier.send(
                    email = address,
                    notice = PrivateDataAccessNotice.STEP_UP_LOCKED,
                    actorName = actorName,
                    occurredAt =
                        network.lapis.cloud.server.dsgvo
                            .nowUtc(),
                )
            }
        }
    }.onFailure { e -> logger.warn { "step-up lockout handling failed: ${e::class.simpleName}" } }
}

/** The addresses of every administrator that can be mailed (not anonymized). Runs inside a transaction. */
internal fun adminEmails(): List<String> =
    (MemberTable innerJoin AccountTable)
        .selectAll()
        .toList()
        .filter { AccountRights.isAdmin(it) && it[MemberTable.anonymizedAt] == null && it[MemberTable.email].isNotBlank() }
        .map { it[MemberTable.email] }
        .distinct()
