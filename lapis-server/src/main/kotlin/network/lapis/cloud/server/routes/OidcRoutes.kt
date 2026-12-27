package network.lapis.cloud.server.routes

import com.nimbusds.jwt.JWTClaimsSet
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.html.ButtonType
import kotlinx.html.FORM
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.optGroup
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.select
import kotlinx.html.strong
import kotlinx.html.ul
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.OidcLoginAuditRecorder
import network.lapis.cloud.server.branding.ResolvedBranding
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OidcAuthorizationCodeTable
import network.lapis.cloud.server.db.generated.OidcClientRedirectUriTable
import network.lapis.cloud.server.db.generated.OidcClientRegistrationTable
import network.lapis.cloud.server.db.generated.OidcHomeServerRegistrationTable
import network.lapis.cloud.server.db.generated.OidcIssuedTokenTable
import network.lapis.cloud.server.db.generated.OidcRpLoginAttemptTable
import network.lapis.cloud.server.db.generated.OidcSigningKeyTable
import network.lapis.cloud.server.federation.FederationConfig
import network.lapis.cloud.server.federation.GuestIdentityBoundToNonGuestMemberException
import network.lapis.cloud.server.federation.OIDC_SIGNING_KEY_ID
import network.lapis.cloud.server.federation.OidcClientRegistrar
import network.lapis.cloud.server.federation.OidcClientRegistrationOutcome
import network.lapis.cloud.server.federation.OidcDiscoveryDocument
import network.lapis.cloud.server.federation.OidcDiscoveryDto
import network.lapis.cloud.server.federation.OidcDynamicClientRegistrationRequest
import network.lapis.cloud.server.federation.OidcDynamicClientRegistrationResponse
import network.lapis.cloud.server.federation.OidcGuestAuthorizeRequest
import network.lapis.cloud.server.federation.OidcGuestClaims
import network.lapis.cloud.server.federation.OidcGuestMemberStore
import network.lapis.cloud.server.federation.OidcJwks
import network.lapis.cloud.server.federation.OidcJwt
import network.lapis.cloud.server.federation.OidcPkce
import network.lapis.cloud.server.federation.OidcRedirectUriMatcher
import network.lapis.cloud.server.federation.OidcScopes
import network.lapis.cloud.server.federation.OidcTokenErrorDto
import network.lapis.cloud.server.federation.OidcTokenResponseDto
import network.lapis.cloud.server.federation.federationHttpClient
import network.lapis.cloud.server.federation.readCappedFederationBodyOrNull
import network.lapis.cloud.server.federation.requireSafeFederationUrl
import network.lapis.cloud.server.geo.CountryDisplayNames
import network.lapis.cloud.server.mcp.McpResource
import network.lapis.cloud.server.mcp.optin.McpMemberBlockStore
import network.lapis.cloud.server.partner.PartnerLoginChoice
import network.lapis.cloud.server.partner.PartnerLoginChoices
import network.lapis.cloud.server.partner.PartnerLoginFilterResult
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.SESSION_COOKIE_NAME
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.SessionTokens
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.auth.safeReturnTo
import network.lapis.cloud.shared.domain.LoginMethod
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.OidcLoginEventType
import network.lapis.cloud.shared.domain.PartnerServerKind
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val OIDC_JSON = Json { ignoreUnknownKeys = true }

/**
 * JSON for the success bodies of the registration and token endpoints that third-party OAuth clients parse with strict schemas
 * (V1.9.88): a key whose value is `null` must be ABSENT, never `"key":null` -- the MCP TypeScript SDK (Claude Code) rejects
 * `"client_secret":null` of a public client ("expected string, received null") and aborts the sign-in after a successful
 * registration. `encodeDefaults` keeps the fields with defaults (`token_type`, `client_secret_expires_at`) on the wire.
 */
private val OAUTH_RESPONSE_JSON =
    Json {
        explicitNulls = false
        encodeDefaults = true
    }

internal const val DCR_ERR_REDIRECT_URIS =
    "redirect_uris must use https; plain http is allowed only for public clients (token_endpoint_auth_method=none) " +
        "on the loopback hosts 127.0.0.1, [::1] or localhost, without userinfo or fragment"
internal const val DCR_ERR_LOOPBACK_REQUIRES_PUBLIC = "plain-http loopback redirect_uris require token_endpoint_auth_method=none"
internal const val DCR_ERR_BACKCHANNEL = "backchannel_logout_uri must use https"
internal const val DCR_ERR_TOO_MANY_REDIRECTS = "too many redirect_uris or a redirect_uri is too long"

private const val DCR_MAX_REDIRECT_URIS = 10
private const val DCR_MAX_REDIRECT_URI_LENGTH = 2048

private val AUTHORIZATION_CODE_TTL = 60.seconds
private val RP_LOGIN_ATTEMPT_TTL = 10.minutes

/**
 * V1.9.99 -- browser binding for the guest-federation RP flow (login-CSRF defense), same idea as
 * `KEYCLOAK_LOGIN_BINDING_COOKIE_NAME`. The `__Host-` prefix is mandatory: sibling subdomains of one
 * registrable domain must not be able to plant it. Value == the raw `state`; an attacker cannot set
 * this cookie in the victim's browser, which is what gives the check its force.
 */
internal const val OIDC_RP_BINDING_COOKIE_NAME = "__Host-lapis_oidc_rp_binding"
private val ACCESS_TOKEN_TTL = 1.hours
private val REFRESH_TOKEN_TTL = 30.days

/** Welle V1.8.1 MCP-Server -- an agent connection's refresh token TTL, see `issueTokens` KDoc. */
private val MCP_REFRESH_TOKEN_TTL = 14.days

/**
 * V0.8.2 OIDC-Gastzugang-Federation -- individual-MEMBER identity federation: a member of "home
 * server A" logging into "visited server B" using their home-server identity. A DIFFERENT
 * mechanism from V0.8.1's server-to-server CONTENT federation (`FederationRoutes.kt`) -- see
 * `25-oidc-guest-federation.kuml.kts` file header.
 *
 * **Scope boundary (deliberate, read before extending)**: this wave builds the OIDC Issuer + OIDC
 * Relying Party + the guest identity/session model needed to represent "a logged-in guest"
 * server-side. It does NOT build: real LTR-earning-as-a-guest mechanics (posting/reacting that
 * costs local LTR), the guest timeline badge/UI (V0.8.4), or Trust-Anchor/OpenID-Federation
 * governance (V0.8.3). Voting rights are NEVER an OIDC scope, full stop -- see [OidcScopes] KDoc.
 *
 * **Standard**: OAuth 2.0 / OpenID Connect. Home server = Identity Provider (IdP) / OIDC Issuer.
 * Visited server = Relying Party (RP) / OAuth client. Every endpoint below is spec-mandated
 * (`/.well-known/...`, `/authorize`, `/token`, `/jwks`, `/register`) -- dedicated Ktor routes, NOT
 * Kilua RPC, same "spec-shaped/pre-auth/external payload shape" reasoning
 * [registerFederationRoutes]/[registerAuthRoutes] already establish for their own non-RPC surfaces.
 *
 * **Client registration**: RFC 7591 Dynamic Client Registration, the open-federation default (no
 * trust-anchor pool yet -- that is V0.8.3). This server needs BOTH a DCR endpoint (as Issuer, for
 * other servers registering as clients against this server) AND DCR client logic (as RP,
 * registering itself against a guest's claimed home server) -- see [OidcClientRegistrar].
 *
 * **PKCE, `state`, `nonce`**: `code_challenge_method=S256` only (this codebase never implements the
 * `plain` PKCE method). `state` is this RP's own CSRF defense on `/rp/callback` -- unguessable,
 * single-use, generated server-side, never accepted twice. `nonce` defeats ID-Token replay across
 * login attempts. `redirect_uri` is validated by EXACT string match, both at `/authorize` (against
 * the client's registered set) and at `/token` (against the SPECIFIC value stored on the
 * authorization code) -- defeats a "register two URIs, redirect to one, redeem against the other"
 * mix-up, on top of the baseline open-redirect defense.
 *
 * **`alg` confusion / ID-Token verification**: see [OidcJwt] KDoc -- RS256 is hard-pinned at the
 * code level, never selected by the token's own header.
 *
 * **SSRF-defense reuse**: every outbound fetch this wave adds (home-server discovery, home-server
 * JWKS, token-endpoint POST, registration-endpoint POST, our own outbound Logout Token delivery)
 * goes through [requireSafeFederationUrl]/[federationHttpClient] UNCHANGED -- no new SSRF-guard
 * code is written this wave (see [network.lapis.cloud.server.federation.requireSafeFederationUrl]
 * KDoc for the one documented residual risk, DNS-rebinding TOCTOU, inherited unchanged).
 *
 * **Back-Channel Logout receiver "reject before fetch"**: [OidcJwt.extractUnverifiedIssuer] is used
 * to look up a KNOWN, already-registered home server BEFORE any JWKS fetch is attempted -- an
 * attacker declaring an unregistered `iss` is rejected immediately, closing the "make us SSRF-fetch
 * an arbitrary attacker-controlled JWKS URL" path before any network call happens (defense in depth
 * on top of [requireSafeFederationUrl], which would also block private-range targets but not a
 * public attacker-controlled server).
 */
fun Route.registerOidcRoutes(
    cookieSecure: Boolean,
    registrationRateLimiter: LoginRateLimiter,
    // Welle V1.8.1 MCP-Server -- mirrors McpConfig.isOperational, passed explicitly (not read from
    // a global) same posture as cookieSecure above. Gates the mcp:member_read scope in discovery,
    // the MCP branch of /authorize, and the block-check gate in issueTokens.
    mcpEnabled: Boolean = false,
    /**
     * Welle V1.8.2b -- mirrors `McpConfig.isWriteOperational`. Ignored when [mcpEnabled] is
     * `false` (there is no write-scope grant to reject if MCP itself is off -- the [mcpEnabled]
     * check already runs first at every call site below). When MCP is on but writing is off, a
     * request naming `mcp:member_write` is REJECTED, not silently narrowed to read-only -- same
     * "client-shaped error, not a silent downgrade" doctrine `OidcScopes.isMcpScopeSet`'s own call
     * sites already establish for a malformed MCP scope set.
     */
    mcpWriteEnabled: Boolean = false,
    /** Welle V1.9.135 -- the instance branding the sign-in / consent pages render their brand chrome from. */
    branding: ResolvedBranding,
) {
    val baseUrl = FederationConfig.publicBaseUrl.trimEnd('/')
    get("/.well-known/openid-configuration") {
        call.respondText(
            OidcDiscoveryDocument.toJson(OidcDiscoveryDocument.build(mcpEnabled = mcpEnabled, mcpWriteEnabled = mcpWriteEnabled)),
            contentType = io.ktor.http.ContentType.Application.Json,
        )
    }

    get("/federation/oidc/jwks") {
        val signingKey = transaction { loadSigningKeyRow() }
        if (signingKey == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, "OIDC signing key not yet provisioned")
            return@get
        }
        call.respondText(
            OidcJwks.buildJwksJson(publicKeyPem = signingKey.publicKeyPem, kid = signingKey.kid),
            contentType = io.ktor.http.ContentType.Application.Json,
        )
    }

    get("/federation/oidc/authorize") {
        val params = call.request.queryParameters
        val responseType = params["response_type"]
        val clientId = params["client_id"]
        val redirectUri = params["redirect_uri"]
        val scopeParam = params["scope"] ?: ""
        val state = params["state"]
        val codeChallenge = params["code_challenge"]
        val codeChallengeMethod = params["code_challenge_method"]
        val nonce = params["nonce"]

        if (responseType != "code" ||
            clientId.isNullOrBlank() ||
            redirectUri.isNullOrBlank() ||
            state.isNullOrBlank() ||
            codeChallenge.isNullOrBlank()
        ) {
            call.respond(HttpStatusCode.BadRequest, "Missing or invalid required authorize parameter(s)")
            return@get
        }
        if (codeChallengeMethod != "S256") {
            call.respond(HttpStatusCode.BadRequest, "code_challenge_method must be S256")
            return@get
        }
        if (!OidcPkce.isWellFormedS256Challenge(codeChallenge)) {
            call.respond(HttpStatusCode.BadRequest, "code_challenge is malformed")
            return@get
        }
        val resourceParam = params["resource"]
        // V1.9.86 -- a client that sends no scope (OAuth 2.1 style, e.g. Claude Code) but targets
        // the MCP resource gets the least-privilege default: read only.
        val requestedScopes =
            scopeParam
                .split(" ")
                .filter { it.isNotBlank() }
                .toSet()
                .ifEmpty {
                    if (mcpEnabled && resourceParam == McpResource.expected()) setOf(OidcScopes.MCP_MEMBER_READ) else emptySet()
                }
        if (requestedScopes.isEmpty() || !requestedScopes.all { it in OidcScopes.ALL }) {
            call.respond(HttpStatusCode.BadRequest, "Missing or unknown scope")
            return@get
        }

        // Welle V1.8.1/V1.8.2 MCP-Server -- an MCP request's scope set must consist EXCLUSIVELY of
        // MCP scopes (mcp:member_read alone, or mcp:member_read + mcp:member_write; never mixed
        // with a guest-federation scope) and requires the operator to have MCP switched on AND a
        // matching RFC 8707 resource parameter. See routes.OidcRoutes class KDoc addendum below,
        // OidcScopes.isMcpScopeSet KDoc, and McpTokenAuth KDoc for the resource-server side.
        val isMcpRequest = requestedScopes.any { it == OidcScopes.MCP_MEMBER_READ || it == OidcScopes.MCP_MEMBER_WRITE }
        // V1.9.86 -- nonce is an OIDC concept: mandatory for guest federation, optional for MCP.
        if (!isMcpRequest && nonce.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, "Missing or invalid required authorize parameter(s)")
            return@get
        }
        val normalizedNonce = nonce?.takeUnless { it.isBlank() }
        if (isMcpRequest) {
            if (!mcpEnabled) {
                call.respond(HttpStatusCode.BadRequest, "MCP access is not enabled on this instance")
                return@get
            }
            if (!OidcScopes.isMcpScopeSet(requestedScopes)) {
                call.respond(HttpStatusCode.BadRequest, "MCP scope requests may only combine mcp:member_read and mcp:member_write")
                return@get
            }
            // Welle V1.8.2b -- second operator switch, see mcpWriteEnabled KDoc above.
            if (!mcpWriteEnabled && OidcScopes.MCP_MEMBER_WRITE in requestedScopes) {
                call.respond(HttpStatusCode.BadRequest, "mcp:member_write is not enabled on this instance")
                return@get
            }
            if (resourceParam != McpResource.expected()) {
                call.respond(HttpStatusCode.BadRequest, "resource parameter must be ${McpResource.expected()}")
                return@get
            }
        }

        val clientRow =
            transaction {
                OidcClientRegistrationTable.selectAll().where { OidcClientRegistrationTable.clientId eq clientId }.singleOrNull()
            }
        if (clientRow == null) {
            call.respond(HttpStatusCode.BadRequest, "Unknown client_id")
            return@get
        }
        val clientRegistrationId = clientRow[OidcClientRegistrationTable.id]
        val isPublicClient = clientRow[OidcClientRegistrationTable.tokenEndpointAuthMethod] == "none"
        val registeredRedirectUris =
            transaction {
                OidcClientRedirectUriTable
                    .selectAll()
                    .where { OidcClientRedirectUriTable.clientRegistrationId eq clientRegistrationId }
                    .map { it[OidcClientRedirectUriTable.redirectUri] }
            }
        val redirectUriRegistered =
            registeredRedirectUris.any {
                OidcRedirectUriMatcher.matches(registered = it, presented = redirectUri, allowLoopbackPortFlexibility = isPublicClient)
            }
        if (!redirectUriRegistered) {
            call.respond(HttpStatusCode.BadRequest, "redirect_uri is not registered for this client")
            return@get
        }

        val current = runCatching { resolveCurrentMember(call) }.getOrNull()
        if (current == null) {
            // V1.9.89: same allowlist as the client and the Keycloak cookie; an unsafe URI (e.g. a double-encoded
            // redirect_uri) is not carried -- the plain login page then ends on the dashboard as before.
            val target = safeReturnTo(call.request.uri)
            // Welle V1.4.6: "/app" prefix -- the member SPA no longer lives at "/", see
            // PublicLandingRoutes KDoc.
            call.respondRedirect(
                if (target != null) "/app#/login?returnTo=" + URLEncoder.encode(target, "UTF-8") else "/app#/login",
            )
            return@get
        }

        call.applyAuthPageHeaders(formAction = AuthFormAction.UNRESTRICTED, imgSrcSelf = branding.servesAnyLogo)
        if (isMcpRequest) {
            call.respondText(
                mcpConsentPageHtml(
                    clientName = clientRow[OidcClientRegistrationTable.clientName],
                    clientId = clientId,
                    redirectUri = redirectUri,
                    scopeParam = requestedScopes.joinToString(" "),
                    state = state,
                    codeChallenge = codeChallenge,
                    nonce = normalizedNonce,
                    resource = resourceParam.orEmpty(),
                    branding = branding,
                    baseUrl = baseUrl,
                ),
                contentType = io.ktor.http.ContentType.Text.Html,
            )
            return@get
        }

        call.respondText(
            consentPageHtml(
                clientName = clientRow[OidcClientRegistrationTable.clientName],
                scopes = requestedScopes,
                clientId = clientId,
                redirectUri = redirectUri,
                scopeParam = requestedScopes.joinToString(" "),
                state = state,
                codeChallenge = codeChallenge,
                nonce = nonce.orEmpty(),
                branding = branding,
                baseUrl = baseUrl,
            ),
            contentType = io.ktor.http.ContentType.Text.Html,
        )
    }

    post("/federation/oidc/authorize/consent") {
        val current =
            runCatching { resolveCurrentMember(call) }.getOrElse {
                call.respond(HttpStatusCode.Unauthorized, "No active session")
                return@post
            }
        val form = call.receiveParameters()
        val decision = form["decision"]
        val clientId = form["client_id"]
        val redirectUri = form["redirect_uri"]
        val scope = form["scope"] ?: ""
        val state = form["state"]
        val codeChallenge = form["code_challenge"]
        val nonce = form["nonce"]?.trim()?.takeUnless { it.isBlank() }
        val resource = form["resource"]?.trim()?.takeUnless { it.isBlank() }
        val connectionLabelRaw = form["connection_label"]?.filterNot { it.isISOControl() }?.trim()?.take(60)

        if (clientId.isNullOrBlank() || redirectUri.isNullOrBlank() || state.isNullOrBlank() || codeChallenge.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, "Missing consent parameter(s)")
            return@post
        }
        if (!OidcPkce.isWellFormedS256Challenge(codeChallenge)) {
            call.respond(HttpStatusCode.BadRequest, "code_challenge is malformed")
            return@post
        }

        // Set-containment, NOT exact string equality -- must mirror the GET /authorize handler's
        // own `isMcpRequest` check above byte-for-byte. A POST straight to this endpoint with e.g.
        // scope="openid mcp:member_read" is independently reachable (see "Defense in depth" comment
        // below) and MUST still be routed through every MCP gate -- mcpEnabled, the
        // isMcpScopeSet shape check, the resource check, the mandatory connection_label, and
        // critically the member's own kill-switch (McpMemberBlockStore.isBlocked). An
        // exact-equality check here let a mixed-scope request skip all five and mint an
        // unrevokable, invisible MCP-scoped grant (see the finding this comment documents).
        val requestedScopes = scope.split(" ").filter { it.isNotBlank() }.toSet()
        // V1.9.99 -- defense in depth: same known-scope check as GET /authorize (a direct POST must not mint a code with an unknown scope).
        if (requestedScopes.isEmpty() || !requestedScopes.all { it in OidcScopes.ALL }) {
            call.respond(HttpStatusCode.BadRequest, "Missing or unknown scope")
            return@post
        }
        val isMcpRequest = requestedScopes.any { it == OidcScopes.MCP_MEMBER_READ || it == OidcScopes.MCP_MEMBER_WRITE }
        // V1.9.86 -- mirrors GET /authorize: nonce is mandatory for every non-MCP (guest federation) grant.
        if (!isMcpRequest && nonce == null) {
            call.respond(HttpStatusCode.BadRequest, "Missing consent parameter(s)")
            return@post
        }
        if (isMcpRequest) {
            // Defense in depth: the GET /authorize handler above already refuses to even RENDER
            // the consent page when MCP is off, but this POST endpoint is independently reachable
            // -- an MCP-scoped grant must never be mintable while the feature is disabled, even if
            // the resulting token could never reach the (unregistered) /mcp transport.
            if (!mcpEnabled) {
                call.respond(HttpStatusCode.BadRequest, "MCP access is not enabled on this instance")
                return@post
            }
            // Same shape rule as GET /authorize (line ~209 above) -- a request outside
            // {mcp:member_read} / {mcp:member_read, mcp:member_write} must never be silently
            // accepted as a plain OIDC grant, nor silently narrowed; it is a client-shaped error.
            if (!OidcScopes.isMcpScopeSet(requestedScopes)) {
                call.respond(HttpStatusCode.BadRequest, "MCP scope requests may only combine mcp:member_read and mcp:member_write")
                return@post
            }
            // Welle V1.8.2b -- mirrors the GET /authorize check above byte-for-byte, same reason
            // (this POST endpoint is independently reachable, see the "Defense in depth" comment
            // above).
            if (!mcpWriteEnabled && OidcScopes.MCP_MEMBER_WRITE in requestedScopes) {
                call.respond(HttpStatusCode.BadRequest, "mcp:member_write is not enabled on this instance")
                return@post
            }
            if (resource != McpResource.expected()) {
                call.respond(HttpStatusCode.BadRequest, "resource parameter must be ${McpResource.expected()}")
                return@post
            }
            if (connectionLabelRaw.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, "connection_label is required")
                return@post
            }
            if (McpMemberBlockStore.isBlocked(memberId = current.memberId)) {
                call.respondRedirect(
                    buildRedirectUrl(redirectUri = redirectUri, params = mapOf("error" to "access_denied", "state" to state)),
                )
                return@post
            }
        }

        val clientRow =
            transaction {
                OidcClientRegistrationTable.selectAll().where { OidcClientRegistrationTable.clientId eq clientId }.singleOrNull()
            }
        if (clientRow == null) {
            call.respond(HttpStatusCode.BadRequest, "Unknown client_id")
            return@post
        }
        val clientRegistrationId = clientRow[OidcClientRegistrationTable.id]
        val isPublicClient = clientRow[OidcClientRegistrationTable.tokenEndpointAuthMethod] == "none"
        val registeredRedirectUris =
            transaction {
                OidcClientRedirectUriTable
                    .selectAll()
                    .where { OidcClientRedirectUriTable.clientRegistrationId eq clientRegistrationId }
                    .map { it[OidcClientRedirectUriTable.redirectUri] }
            }
        val redirectUriRegistered =
            registeredRedirectUris.any {
                OidcRedirectUriMatcher.matches(registered = it, presented = redirectUri, allowLoopbackPortFlexibility = isPublicClient)
            }
        if (!redirectUriRegistered) {
            call.respond(HttpStatusCode.BadRequest, "redirect_uri is not registered for this client")
            return@post
        }

        if (decision != "allow") {
            call.respondRedirect(buildRedirectUrl(redirectUri = redirectUri, params = mapOf("error" to "access_denied", "state" to state)))
            return@post
        }

        val rawCode = SessionTokens.newRawToken()
        val now = nowLocalDateTime()
        // Persist the NORMALIZED scope (deduplicated, single-space-joined, trimmed) rather than the
        // raw form field -- every downstream consumer (McpTokenAuth, McpTokenRevoker,
        // McpAccessService, the `scope.trim() ==` checks below in this file) compares against the
        // scope stored here with exact/set equality against the canonical literal. A raw value like
        // "mcp:member_read " or "mcp:member_read  mcp:member_read" is set-equal to `requestedScopes`
        // above (so it already passed every MCP gate) but would NOT exact-match downstream, minting
        // a token that authenticates nowhere, is invisible in the member's connection list, and is
        // never reachable by the kill-switch's revocation -- silently unusable and unrevokable.
        val normalizedScope = requestedScopes.joinToString(" ")
        transaction {
            OidcAuthorizationCodeTable.insert {
                it[id] = Uuid.random()
                it[codeHash] = SessionTokens.hash(rawCode)
                it[OidcAuthorizationCodeTable.clientRegistrationId] = clientRegistrationId
                it[memberId] = current.memberId
                it[OidcAuthorizationCodeTable.redirectUri] = redirectUri
                it[OidcAuthorizationCodeTable.scope] = normalizedScope
                it[OidcAuthorizationCodeTable.codeChallenge] = codeChallenge
                it[OidcAuthorizationCodeTable.nonce] = nonce
                it[createdAt] = now
                it[expiresAt] = plus(start = now, duration = AUTHORIZATION_CODE_TTL)
                it[consumedAt] = null
                it[OidcAuthorizationCodeTable.resource] = resource
                it[OidcAuthorizationCodeTable.connectionLabel] = connectionLabelRaw
            }
        }
        call.respondRedirect(buildRedirectUrl(redirectUri = redirectUri, params = mapOf("code" to rawCode, "state" to state)))
    }

    post("/federation/oidc/token") {
        val form = call.receiveParameters()
        val grantType = form["grant_type"]
        val clientId = form["client_id"]
        val clientSecret = form["client_secret"]

        if (clientId.isNullOrBlank()) {
            call.respondText(
                OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_client")),
                contentType = io.ktor.http.ContentType.Application.Json,
                status = HttpStatusCode.BadRequest,
            )
            return@post
        }
        val clientRow =
            transaction {
                OidcClientRegistrationTable.selectAll().where { OidcClientRegistrationTable.clientId eq clientId }.singleOrNull()
            }
        // Welle V1.8.1 MCP-Server -- a public client (token_endpoint_auth_method="none", see
        // OidcRoutes MCP-Zweig KDoc) authenticates via PKCE alone and MUST NOT present a
        // client_secret at all; a confidential client is unchanged (bounded-time-safe hash
        // comparison, secret is mandatory).
        val isPublicClient = clientRow?.get(OidcClientRegistrationTable.tokenEndpointAuthMethod) == "none"
        val clientSecretValid =
            when {
                clientRow == null -> false
                isPublicClient -> clientSecret.isNullOrBlank()
                clientSecret.isNullOrBlank() -> false
                else ->
                    MessageDigest.isEqual(
                        SessionTokens.hash(clientSecret).toByteArray(Charsets.UTF_8),
                        clientRow[OidcClientRegistrationTable.clientSecretHash].toByteArray(Charsets.UTF_8),
                    )
            }
        if (clientRow == null || !clientSecretValid) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
                remoteParty = clientId,
                reason = "INVALID_CLIENT",
            )
            call.respondText(
                OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_client")),
                contentType = io.ktor.http.ContentType.Application.Json,
                status = HttpStatusCode.Unauthorized,
            )
            return@post
        }
        val clientRegistrationId = clientRow[OidcClientRegistrationTable.id]

        when (grantType) {
            "authorization_code" ->
                handleAuthorizationCodeGrant(
                    call = call,
                    form = form,
                    clientRegistrationId = clientRegistrationId,
                    clientId = clientId,
                )
            "refresh_token" ->
                handleRefreshTokenGrant(
                    call = call,
                    form = form,
                    clientRegistrationId = clientRegistrationId,
                    clientId = clientId,
                )
            else -> {
                call.respondText(
                    OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "unsupported_grant_type")),
                    contentType = io.ktor.http.ContentType.Application.Json,
                    status = HttpStatusCode.BadRequest,
                )
            }
        }
    }

    post("/federation/oidc/register") {
        val ipKey = "ip:${call.request.origin.remoteHost}"
        if (!registrationRateLimiter.checkAllowed(ipKey)) {
            call.respond(HttpStatusCode.TooManyRequests, "Too many registration attempts -- try again later")
            return@post
        }
        // Every attempt (successful or not) counts against the throttle -- this is an open,
        // unauthenticated, spam-prone endpoint, not a brute-force-only guard like the login limiter.
        registrationRateLimiter.recordFailure(ipKey)

        val body =
            runCatching {
                OIDC_JSON.decodeFromString(
                    OidcDynamicClientRegistrationRequest.serializer(),
                    call.receiveText(),
                )
            }.getOrNull()
        if (body == null || body.client_name.isBlank() || body.redirect_uris.isEmpty()) {
            call.respond(HttpStatusCode.BadRequest, "client_name and at least one redirect_uri are required")
            return@post
        }
        // Welle V1.8.1 MCP-Server -- only "client_secret_post" (default) and "none" (public client,
        // PKCE-only) are accepted; anything else is rejected outright.
        val authMethod = body.token_endpoint_auth_method
        if (authMethod != "client_secret_post" && authMethod != "none") {
            call.respond(HttpStatusCode.BadRequest, "token_endpoint_auth_method must be client_secret_post or none")
            return@post
        }
        // Welle V1.8.1 MCP-Server -- "none" (public, PKCE-only client) exists FOR MCP agents (see
        // the HTTPS-only-gate comment below, "the ONE exception"); it must therefore be gated by
        // the same mcpEnabled flag as every other MCP surface (GET /authorize, POST
        // /authorize/consent, the scopes/auth-methods advertised in discovery). Without this gate,
        // an operator who leaves LAPIS_MCP_ENABLED unset (the documented OFF default) still exposes
        // both a client-secret-free registration path AND the loopback plain-HTTP redirect_uri
        // relaxation via this open, unauthenticated DCR endpoint.
        if (authMethod == "none" && !mcpEnabled) {
            call.respond(HttpStatusCode.BadRequest, "token_endpoint_auth_method 'none' is not enabled on this instance")
            return@post
        }
        val isPublicClient = authMethod == "none"
        // HTTPS-only gate -- see class KDoc: this is the root defense against ever sending an
        // authorization code to a plain-HTTP (interceptable) redirect target. The ONE exception
        // (Welle V1.8.1, widened V1.9.86): a PUBLIC client may register a plain-HTTP loopback
        // redirect_uri on 127.0.0.1, [::1] or localhost (RFC 8252 §7.3; localhost per
        // OidcRedirectUriMatcher KDoc) -- a local CLI/desktop agent cannot obtain a certificate for
        // its own OS-assigned ephemeral loopback port. backchannel_logout_uri remains HTTPS-only,
        // unconditionally, for every client. Error messages never echo the submitted values.
        if (body.redirect_uris.size > DCR_MAX_REDIRECT_URIS || body.redirect_uris.any { it.length > DCR_MAX_REDIRECT_URI_LENGTH }) {
            call.respond(HttpStatusCode.BadRequest, DCR_ERR_TOO_MANY_REDIRECTS)
            return@post
        }
        if (body.redirect_uris.any { !it.startsWith("https://") && !isPublicClient && OidcRedirectUriMatcher.isLoopbackRedirectUri(it) }) {
            call.respond(HttpStatusCode.BadRequest, DCR_ERR_LOOPBACK_REQUIRES_PUBLIC)
            return@post
        }
        val redirectUrisOk =
            body.redirect_uris.all { uri ->
                uri.startsWith("https://") || (isPublicClient && OidcRedirectUriMatcher.isLoopbackRedirectUri(uri))
            }
        if (!redirectUrisOk) {
            call.respond(HttpStatusCode.BadRequest, DCR_ERR_REDIRECT_URIS)
            return@post
        }
        if (body.backchannel_logout_uri != null && !body.backchannel_logout_uri.startsWith("https://")) {
            call.respond(HttpStatusCode.BadRequest, DCR_ERR_BACKCHANNEL)
            return@post
        }

        val newClientId = Uuid.random().toString()
        // A public client gets NO real secret -- a freshly generated, never-disclosed random value
        // is hashed and stored anyway (clientSecretHash stays NOT NULL) so that no presented
        // secret could ever match it; see OidcRoutes /token MCP-Zweig KDoc.
        val rawClientSecret = SessionTokens.newRawToken()
        val now = nowLocalDateTime()
        transaction {
            val registrationId = Uuid.random()
            OidcClientRegistrationTable.insert {
                it[id] = registrationId
                it[OidcClientRegistrationTable.clientId] = newClientId
                it[clientSecretHash] = SessionTokens.hash(rawClientSecret)
                it[clientName] = body.client_name
                it[backchannelLogoutUri] = body.backchannel_logout_uri
                it[createdAt] = now
                it[tokenEndpointAuthMethod] = authMethod
            }
            body.redirect_uris.forEach { uri ->
                OidcClientRedirectUriTable.insert {
                    it[id] = Uuid.random()
                    it[clientRegistrationId] = registrationId
                    it[redirectUri] = uri
                }
            }
        }
        call.respondText(
            text =
                OAUTH_RESPONSE_JSON.encodeToString(
                    OidcDynamicClientRegistrationResponse.serializer(),
                    OidcDynamicClientRegistrationResponse(
                        client_id = newClientId,
                        client_secret = if (isPublicClient) null else rawClientSecret,
                        client_id_issued_at = now.toInstant(TimeZone.UTC).epochSeconds,
                        client_secret_expires_at = 0,
                        redirect_uris = body.redirect_uris,
                        grant_types = listOf("authorization_code", "refresh_token"),
                        response_types = listOf("code"),
                        token_endpoint_auth_method = authMethod,
                    ),
                ),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.Created,
        )
    }

    get("/federation/oidc/rp/login") {
        // UNRESTRICTED: the POST answers with a 302 to the discovered authorization_endpoint of the foreign home server,
        // which Chrome would check against `form-action 'self'` and block.
        call.applyAuthPageHeaders(formAction = AuthFormAction.UNRESTRICTED, imgSrcSelf = branding.servesAnyLogo)
        // V1.9.258 -- an empty list (none configured, or the admin hides the partner list) means: the page is exactly the plain form.
        val all = PartnerLoginChoices.current()
        val picker =
            if (all.isEmpty()) {
                null
            } else {
                val query = PartnerLoginChoices.normalizeQuery(call.request.queryParameters["q"])
                val result = PartnerLoginChoices.filter(all = all, query = query)
                val wanted = PartnerLoginChoices.canonicalChoiceOrNull(call.request.queryParameters["partner"])
                // Only hosts of the list ever come back onto the page; an unknown ?partner= is dropped.
                val selected =
                    result.shown.firstOrNull { it.host == wanted }?.host
                        ?: result.shown
                            .singleOrNull()
                            ?.takeIf { query != null }
                            ?.host
                RpPartnerPicker(result = result, totalAvailable = all.size, selectedHost = selected)
            }
        call.respondText(
            rpLoginFormHtml(branding = branding, baseUrl = baseUrl, picker = picker),
            contentType = io.ktor.http.ContentType.Text.Html,
        )
    }

    post("/federation/oidc/rp/login") {
        // V1.9.99 (B2) -- a foreign page must not be able to start this flow in the visitor's browser.
        if (!isSameOriginRequest(
                headers = call.request.headers,
                canonicalOrigin = runCatching { URI(FederationConfig.publicBaseUrl) }.getOrNull(),
            )
        ) {
            call.respond(HttpStatusCode.Forbidden, "Cross-origin request rejected")
            return@post
        }
        val form = call.receiveParameters()
        val rawInput =
            when (val input = resolveRpLoginInput(form)) {
                is RpLoginInput.Missing -> {
                    call.respond(HttpStatusCode.BadRequest, "home_server is required")
                    return@post
                }
                is RpLoginInput.RejectedChoice -> {
                    OidcLoginAuditRecorder.record(
                        eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                        remoteParty = input.raw.filterNot { it.isISOControl() }.take(RP_CHOICE_AUDIT_MAX_CHARS),
                        reason = "PARTNER_CHOICE_NOT_LISTED",
                    )
                    call.respondAuthErrorPage(
                        error = OidcLoginError.INVALID_HOME_SERVER,
                        status = HttpStatusCode.BadRequest,
                        branding = branding,
                        baseUrl = baseUrl,
                    )
                    return@post
                }
                is RpLoginInput.FreeText -> input.raw
                is RpLoginInput.Choice -> "https://${input.host}"
            }
        val homeServer = normalizeHomeServerOrigin(rawInput)
        if (homeServer == null) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = rawInput.take(2048),
                reason = "INVALID_HOME_SERVER_URL",
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.INVALID_HOME_SERVER,
                status = HttpStatusCode.BadRequest,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@post
        }

        val discovery = fetchDiscoveryDocument(homeServer)
        if (discovery == null) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = homeServer,
                reason = "DISCOVERY_FAILED",
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.DISCOVERY_FAILED,
                status = HttpStatusCode.BadGateway,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@post
        }
        if (discovery.issuer != homeServer) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = homeServer,
                reason = "ISSUER_MISMATCH",
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.ISSUER_MISMATCH,
                status = HttpStatusCode.BadGateway,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@post
        }

        val registrationRow =
            transaction {
                OidcHomeServerRegistrationTable
                    .selectAll()
                    .where {
                        OidcHomeServerRegistrationTable.issuerUrl eq
                            homeServer
                    }.singleOrNull()
            }
        val registration =
            registrationRow ?: run {
                if (!discovery.registration_endpoint.startsWith("https://")) {
                    OidcLoginAuditRecorder.record(
                        eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                        remoteParty = homeServer,
                        reason = "REGISTRATION_ENDPOINT_NOT_HTTPS",
                    )
                    return@run null
                }
                val redirectUri = "${FederationConfig.publicBaseUrl}/federation/oidc/rp/callback"
                val backchannelUri = "${FederationConfig.publicBaseUrl}/federation/oidc/backchannel-logout"
                val outcome =
                    OidcClientRegistrar.register(
                        registrationEndpoint = discovery.registration_endpoint,
                        clientName = "Lapis Cloud",
                        redirectUri = redirectUri,
                        backchannelLogoutUri = backchannelUri,
                    )
                when (outcome) {
                    is OidcClientRegistrationOutcome.Failure -> {
                        OidcLoginAuditRecorder.record(
                            eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                            remoteParty = homeServer,
                            reason = "DCR_FAILED:${outcome.reason}".take(255),
                        )
                        null
                    }
                    is OidcClientRegistrationOutcome.Success -> {
                        val now = nowLocalDateTime()
                        transaction {
                            OidcHomeServerRegistrationTable.insert {
                                it[id] = Uuid.random()
                                it[issuerUrl] = homeServer
                                it[authorizationEndpoint] = discovery.authorization_endpoint
                                it[tokenEndpoint] = discovery.token_endpoint
                                it[jwksUri] = discovery.jwks_uri
                                it[clientId] = outcome.response.client_id
                                // Non-null is guaranteed by OidcClientRegistrar.register -- a null
                                // client_secret there is already turned into a Failure outcome, see
                                // that function's own KDoc.
                                it[clientSecret] = requireNotNull(outcome.response.client_secret)
                                it[registeredAt] = now
                            }
                        }
                        transaction {
                            OidcHomeServerRegistrationTable
                                .selectAll()
                                .where {
                                    OidcHomeServerRegistrationTable.issuerUrl eq
                                        homeServer
                                }.single()
                        }
                    }
                }
            }
        if (registration == null) {
            call.respondAuthErrorPage(
                error = OidcLoginError.REGISTRATION_FAILED,
                status = HttpStatusCode.BadGateway,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@post
        }

        val state = SessionTokens.newRawToken()
        val nonce = SessionTokens.newRawToken()
        val codeVerifier = SessionTokens.newRawToken()
        val codeChallenge = OidcPkce.codeChallengeS256(codeVerifier)
        val redirectUri = "${FederationConfig.publicBaseUrl}/federation/oidc/rp/callback"
        val now = nowLocalDateTime()
        transaction {
            OidcRpLoginAttemptTable.insert {
                it[id] = Uuid.random()
                it[stateHash] = SessionTokens.hash(state)
                it[homeServerRegistrationId] = registration[OidcHomeServerRegistrationTable.id]
                it[OidcRpLoginAttemptTable.codeVerifier] = codeVerifier
                it[OidcRpLoginAttemptTable.nonce] = nonce
                it[OidcRpLoginAttemptTable.redirectUri] = redirectUri
                it[createdAt] = now
                it[expiresAt] = plus(start = now, duration = RP_LOGIN_ATTEMPT_TTL)
                it[consumedAt] = null
            }
        }

        val authorizeUrl =
            OidcGuestAuthorizeRequest.buildAuthorizeUrl(
                authorizationEndpoint = registration[OidcHomeServerRegistrationTable.authorizationEndpoint],
                clientId = registration[OidcHomeServerRegistrationTable.clientId],
                redirectUri = redirectUri,
                state = state,
                codeChallenge = codeChallenge,
                nonce = nonce,
            )
        // V1.9.99 (B1) -- bind this browser to the attempt; checked at /rp/callback.
        appendRpBindingCookie(call = call, state = state)
        call.respondRedirect(authorizeUrl)
    }

    get("/federation/oidc/rp/callback") {
        val params = call.request.queryParameters
        val code = params["code"]
        val state = params["state"]
        val error = params["error"]

        if (state.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, "Missing state parameter")
            return@get
        }
        val stateHashValue = SessionTokens.hash(state)
        val now = nowLocalDateTime()
        val attempt =
            transaction {
                val row =
                    OidcRpLoginAttemptTable
                        .selectAll()
                        .where {
                            (OidcRpLoginAttemptTable.stateHash eq stateHashValue) and
                                OidcRpLoginAttemptTable.consumedAt.isNull() and
                                (OidcRpLoginAttemptTable.expiresAt greater now)
                        }.forUpdate()
                        .singleOrNull() ?: return@transaction null
                val updated =
                    OidcRpLoginAttemptTable.update({
                        (OidcRpLoginAttemptTable.stateHash eq stateHashValue) and OidcRpLoginAttemptTable.consumedAt.isNull()
                    }) { it[consumedAt] = now }
                if (updated == 0) return@transaction null
                row
            }
        if (attempt == null) {
            // CSRF/replay defense: an attacker cannot forge this callback without knowing a
            // `state` value this server itself generated and never disclosed except via the 302
            // Location header to the legitimate browser.
            OidcLoginAuditRecorder.record(eventType = OidcLoginEventType.RP_LOGIN_FAILED, reason = "UNKNOWN_OR_EXPIRED_STATE")
            call.respondAuthErrorPage(
                error = OidcLoginError.INVALID_ATTEMPT,
                status = HttpStatusCode.Unauthorized,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@get
        }

        val registration =
            transaction {
                OidcHomeServerRegistrationTable
                    .selectAll()
                    .where {
                        OidcHomeServerRegistrationTable.id eq
                            attempt[OidcRpLoginAttemptTable.homeServerRegistrationId]
                    }.single()
            }
        val homeServerIssuer = registration[OidcHomeServerRegistrationTable.issuerUrl]

        // V1.9.99 (B1) -- the state row is genuine, but that alone does not prove THIS browser started
        // the attempt (login CSRF). The binding cookie (value == state) is expired in every case.
        val bindingCookie = call.request.cookies[OIDC_RP_BINDING_COOKIE_NAME]
        val bindingOk =
            bindingCookie != null && MessageDigest.isEqual(bindingCookie.toByteArray(), state.toByteArray())
        expireRpBindingCookie(call)
        if (!bindingOk) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = homeServerIssuer,
                reason = "BROWSER_BINDING_MISMATCH",
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.INVALID_ATTEMPT,
                status = HttpStatusCode.Unauthorized,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@get
        }

        if (error != null || code.isNullOrBlank()) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = homeServerIssuer,
                reason =
                    (
                        error
                            ?: "MISSING_CODE"
                    ).take(255),
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.NOT_COMPLETED,
                status = HttpStatusCode.Unauthorized,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@get
        }

        val tokenResponse =
            runCatching {
                val tokenEndpoint = registration[OidcHomeServerRegistrationTable.tokenEndpoint]
                val target = requireSafeFederationUrl(urlString = tokenEndpoint)
                federationHttpClient(target).use { client ->
                    val response =
                        client.post(tokenEndpoint) {
                            setBody(
                                FormDataContent(
                                    Parameters.build {
                                        append("grant_type", "authorization_code")
                                        append("code", code)
                                        append("redirect_uri", attempt[OidcRpLoginAttemptTable.redirectUri])
                                        append("client_id", registration[OidcHomeServerRegistrationTable.clientId])
                                        append("client_secret", registration[OidcHomeServerRegistrationTable.clientSecret])
                                        append("code_verifier", attempt[OidcRpLoginAttemptTable.codeVerifier])
                                    },
                                ),
                            )
                        }
                    if (!response.status.isSuccess()) return@use null
                    val bytes = response.readCappedFederationBodyOrNull() ?: return@use null
                    runCatching {
                        OIDC_JSON.decodeFromString(
                            OidcTokenResponseDto.serializer(),
                            bytes.toString(Charsets.UTF_8),
                        )
                    }.getOrNull()
                }
            }.getOrNull()
        if (tokenResponse == null) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = homeServerIssuer,
                reason = "TOKEN_EXCHANGE_FAILED",
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.CODE_EXCHANGE_FAILED,
                status = HttpStatusCode.BadGateway,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@get
        }

        val jwksJson =
            runCatching {
                val jwksUri = registration[OidcHomeServerRegistrationTable.jwksUri]
                val target = requireSafeFederationUrl(urlString = jwksUri)
                federationHttpClient(target).use { client ->
                    val response = client.get(jwksUri)
                    if (!response.status.isSuccess()) return@use null
                    response.readCappedFederationBodyOrNull()?.toString(Charsets.UTF_8)
                }
            }.getOrNull()
        if (jwksJson == null) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = homeServerIssuer,
                reason = "JWKS_FETCH_FAILED",
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.JWKS_FAILED,
                status = HttpStatusCode.BadGateway,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@get
        }

        val kid = OidcJwt.extractUnverifiedKid(tokenResponse.id_token)
        val publicKeyPem = kid?.let { OidcJwks.findRsaPublicKeyPem(jwksJson = jwksJson, kid = it) }
        if (publicKeyPem == null) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = homeServerIssuer,
                reason = "UNKNOWN_KID",
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.UNKNOWN_KEY,
                status = HttpStatusCode.Unauthorized,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@get
        }

        val verification =
            OidcJwt.verifyIdToken(
                compact = tokenResponse.id_token,
                publicKeyPem = publicKeyPem,
                expectedIssuer = homeServerIssuer,
                expectedAudience = registration[OidcHomeServerRegistrationTable.clientId],
                expectedNonce = attempt[OidcRpLoginAttemptTable.nonce],
            )
        if (verification is OidcJwt.VerificationResult.Invalid) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = homeServerIssuer,
                reason = verification.reason,
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.TOKEN_VERIFICATION_FAILED,
                status = HttpStatusCode.Unauthorized,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@get
        }
        val claims = (verification as OidcJwt.VerificationResult.Valid).claims
        val subject = claims.subject
        if (subject.isNullOrBlank()) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                remoteParty = homeServerIssuer,
                reason = "MISSING_SUB",
            )
            call.respondAuthErrorPage(
                error = OidcLoginError.MISSING_SUBJECT,
                status = HttpStatusCode.Unauthorized,
                branding = branding,
                baseUrl = baseUrl,
            )
            return@get
        }

        val guestClaims =
            OidcGuestClaims(
                issuer = homeServerIssuer,
                subject = subject,
                name = runCatching { claims.getStringClaim("name") }.getOrNull(),
                picture = runCatching { claims.getStringClaim("picture") }.getOrNull(),
                preferredUsername = runCatching { claims.getStringClaim("preferred_username") }.getOrNull(),
                homeserverUrl = runCatching { claims.getStringClaim("homeserver_url") }.getOrNull() ?: homeServerIssuer,
                membershipStatus = runCatching { claims.getStringClaim("membership_status") }.getOrNull(),
            )
        // The home server's own token response's `scope` is what it actually granted -- this
        // server's local org policy further intersects it against the scopes THIS org's
        // configuration allows a guest to be granted (deferred to a future org-settings knob this
        // wave, see class KDoc "Explicit non-goals" -- for now, every scope the home server
        // returned that this server also recognizes is honored; "pzb:comment"/"pzb:post_paid" are
        // recognized as scope literals but NOT wired into any write path yet, so granting them here
        // has no economic/posting effect this wave regardless).
        // V1.9.99: MCP scopes are never honored for a guest (see OidcScopes.FEDERATION); the result is de-duplicated and length-bounded.
        val grantedScope = OidcGuestAuthorizeRequest.grantedScope(tokenResponse.scope)

        // Review finding N5 fix (round 2): `resolveOrCreateGuestMember` can throw
        // `GuestIdentityBoundToNonGuestMemberException` for the rare "identity already bound to a
        // non-GUEST member" edge case -- caught here and turned into the same `401` + audit-row
        // shape every other rejection in this handler uses, instead of an unhandled `500` with no
        // audit trail.
        val memberId =
            try {
                OidcGuestMemberStore.resolveOrCreateGuestMember(claims = guestClaims, grantedScope = grantedScope)
            } catch (e: GuestIdentityBoundToNonGuestMemberException) {
                OidcLoginAuditRecorder.record(
                    eventType = OidcLoginEventType.RP_LOGIN_FAILED,
                    remoteParty = homeServerIssuer,
                    reason = "GUEST_IDENTITY_BOUND_TO_NON_GUEST_MEMBER",
                )
                call.respondAuthErrorPage(
                    error = OidcLoginError.IDENTITY_ALREADY_LINKED,
                    status = HttpStatusCode.Unauthorized,
                    branding = branding,
                    baseUrl = baseUrl,
                )
                return@get
            }
        val issuedSession = SessionStore.createSession(memberId = memberId, loginMethod = LoginMethod.OIDC_FEDERATION)
        call.response.cookies.append(
            Cookie(
                name = SESSION_COOKIE_NAME,
                value = issuedSession.rawToken,
                encoding = CookieEncoding.URI_ENCODING,
                maxAge = SessionStore.SESSION_TTL.inWholeSeconds.toInt(),
                path = "/",
                secure = cookieSecure,
                httpOnly = true,
                extensions = mapOf("SameSite" to "Strict"),
            ),
        )
        OidcLoginAuditRecorder.record(eventType = OidcLoginEventType.RP_LOGIN_SUCCESS, memberId = memberId, remoteParty = homeServerIssuer)
        // Welle V1.4.6: "/app" prefix -- the member SPA no longer lives at "/", see
        // PublicLandingRoutes KDoc. "/" is now the anonymous, server-rendered landing page and
        // does no cookie inspection, so a bare "/" redirect here would strand a freshly
        // authenticated guest on marketing content instead of the dashboard.
        call.respondRedirect("/app#/dashboard")
    }

    post("/federation/oidc/backchannel-logout") {
        val form = call.receiveParameters()
        val logoutToken = form["logout_token"]
        if (logoutToken.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, "logout_token is required")
            return@post
        }

        val claimedIssuer = OidcJwt.extractUnverifiedIssuer(logoutToken)
        if (claimedIssuer.isNullOrBlank()) {
            call.respond(HttpStatusCode.BadRequest, "Malformed logout_token")
            return@post
        }
        // "reject before fetch" -- see class KDoc.
        val registration =
            transaction {
                OidcHomeServerRegistrationTable
                    .selectAll()
                    .where {
                        OidcHomeServerRegistrationTable.issuerUrl eq
                            claimedIssuer
                    }.singleOrNull()
            }
        if (registration == null) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.BACKCHANNEL_LOGOUT_RECEIVED,
                remoteParty = claimedIssuer,
                reason = "UNKNOWN_ISSUER",
            )
            call.respond(HttpStatusCode.BadRequest, "Unknown issuer")
            return@post
        }

        val jwksJson =
            runCatching {
                val jwksUri = registration[OidcHomeServerRegistrationTable.jwksUri]
                val target = requireSafeFederationUrl(urlString = jwksUri)
                federationHttpClient(target).use { client ->
                    val response = client.get(jwksUri)
                    if (!response.status.isSuccess()) return@use null
                    response.readCappedFederationBodyOrNull()?.toString(Charsets.UTF_8)
                }
            }.getOrNull()
        if (jwksJson == null) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.BACKCHANNEL_LOGOUT_RECEIVED,
                remoteParty = claimedIssuer,
                reason = "JWKS_FETCH_FAILED",
            )
            call.respond(HttpStatusCode.BadRequest, "Could not fetch signing keys")
            return@post
        }
        val kid = OidcJwt.extractUnverifiedKid(logoutToken)
        val publicKeyPem = kid?.let { OidcJwks.findRsaPublicKeyPem(jwksJson = jwksJson, kid = it) }
        if (publicKeyPem == null) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.BACKCHANNEL_LOGOUT_RECEIVED,
                remoteParty = claimedIssuer,
                reason = "UNKNOWN_KID",
            )
            call.respond(HttpStatusCode.BadRequest, "Unknown signing key")
            return@post
        }

        val verification =
            OidcJwt.verifyLogoutToken(
                compact = logoutToken,
                publicKeyPem = publicKeyPem,
                expectedIssuer = registration[OidcHomeServerRegistrationTable.issuerUrl],
                expectedAudience = registration[OidcHomeServerRegistrationTable.clientId],
            )
        if (verification is OidcJwt.VerificationResult.Invalid) {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.BACKCHANNEL_LOGOUT_RECEIVED,
                remoteParty = claimedIssuer,
                reason = verification.reason,
            )
            call.respond(HttpStatusCode.BadRequest, "Invalid logout_token: ${verification.reason}")
            return@post
        }

        val subject = (verification as OidcJwt.VerificationResult.Valid).claims.subject
        val guestMemberId =
            subject?.let { sub ->
                transaction {
                    (AccountTable innerJoin MemberTable)
                        .selectAll()
                        .where { (AccountTable.oidcIssuer eq claimedIssuer) and (AccountTable.oidcSubject eq sub) }
                        .singleOrNull()
                        ?.get(MemberTable.id)
                }
            }
        // Idempotent, no information leak: 200 whether or not the subject is currently known here.
        if (guestMemberId != null) {
            SessionStore.revokeAllForMember(memberId = guestMemberId)
        }
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.BACKCHANNEL_LOGOUT_RECEIVED,
            memberId = guestMemberId,
            remoteParty = claimedIssuer,
        )
        call.respond(HttpStatusCode.OK)
    }
}

private data class SigningKeyRow(
    val kid: String,
    val publicKeyPem: String,
    val privateKeyPem: String,
)

private fun loadSigningKeyRow(): SigningKeyRow? =
    OidcSigningKeyTable
        .selectAll()
        .where { OidcSigningKeyTable.id eq OIDC_SIGNING_KEY_ID }
        .singleOrNull()
        ?.let {
            SigningKeyRow(
                kid = it[OidcSigningKeyTable.kid],
                publicKeyPem = it[OidcSigningKeyTable.publicKeyPem],
                privateKeyPem = it[OidcSigningKeyTable.privateKeyPem],
            )
        }

private suspend fun handleAuthorizationCodeGrant(
    call: io.ktor.server.application.ApplicationCall,
    form: Parameters,
    clientRegistrationId: Uuid,
    clientId: String,
) {
    val code = form["code"]
    val redirectUri = form["redirect_uri"]
    val codeVerifier = form["code_verifier"]
    if (code.isNullOrBlank() || redirectUri.isNullOrBlank() || codeVerifier.isNullOrBlank()) {
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_request")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }

    val codeHashValue = SessionTokens.hash(code)
    val now = nowLocalDateTime()
    val consumedRow =
        transaction {
            val row =
                OidcAuthorizationCodeTable
                    .selectAll()
                    .where {
                        (OidcAuthorizationCodeTable.codeHash eq codeHashValue) and
                            OidcAuthorizationCodeTable.consumedAt.isNull() and
                            (OidcAuthorizationCodeTable.expiresAt greater now)
                    }.forUpdate()
                    .singleOrNull() ?: return@transaction null
            val updated =
                OidcAuthorizationCodeTable.update({
                    (OidcAuthorizationCodeTable.codeHash eq codeHashValue) and OidcAuthorizationCodeTable.consumedAt.isNull()
                }) { it[consumedAt] = now }
            if (updated == 0) return@transaction null
            row
        }
    if (consumedRow == null) {
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
            remoteParty = clientId,
            reason = "INVALID_OR_EXPIRED_CODE",
        )
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_grant")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }
    if (consumedRow[OidcAuthorizationCodeTable.clientRegistrationId] != clientRegistrationId) {
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
            memberId = consumedRow[OidcAuthorizationCodeTable.memberId],
            remoteParty = clientId,
            reason = "CLIENT_MISMATCH",
        )
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_grant")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }
    if (consumedRow[OidcAuthorizationCodeTable.redirectUri] != redirectUri) {
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
            memberId = consumedRow[OidcAuthorizationCodeTable.memberId],
            remoteParty = clientId,
            reason = "REDIRECT_URI_MISMATCH",
        )
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_grant")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }
    val expectedChallenge = OidcPkce.codeChallengeS256(codeVerifier)
    if (expectedChallenge != consumedRow[OidcAuthorizationCodeTable.codeChallenge]) {
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
            memberId = consumedRow[OidcAuthorizationCodeTable.memberId],
            remoteParty = clientId,
            reason = "PKCE_VERIFIER_MISMATCH",
        )
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_grant")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }

    // V1.9.86 (RFC 8707): a resource indicator presented at the token endpoint must equal the one
    // bound at authorization time. The code is already consumed -- a failed attempt burns it.
    val requestedResource = form["resource"]?.trim()?.takeUnless { it.isBlank() }
    if (requestedResource != null && requestedResource != consumedRow[OidcAuthorizationCodeTable.resource]) {
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
            memberId = consumedRow[OidcAuthorizationCodeTable.memberId],
            remoteParty = clientId,
            reason = "RESOURCE_MISMATCH",
        )
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_target")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }

    val memberId = consumedRow[OidcAuthorizationCodeTable.memberId]
    val scope = consumedRow[OidcAuthorizationCodeTable.scope]
    val nonce = consumedRow[OidcAuthorizationCodeTable.nonce]
    issueTokens(
        call = call,
        clientRegistrationId = clientRegistrationId,
        clientId = clientId,
        memberId = memberId,
        scope = scope,
        nonce = nonce,
        resource = consumedRow[OidcAuthorizationCodeTable.resource],
        connectionLabel = consumedRow[OidcAuthorizationCodeTable.connectionLabel],
    )
}

private suspend fun handleRefreshTokenGrant(
    call: io.ktor.server.application.ApplicationCall,
    form: Parameters,
    clientRegistrationId: Uuid,
    clientId: String,
) {
    val refreshToken = form["refresh_token"]
    if (refreshToken.isNullOrBlank()) {
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_request")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }
    val refreshHashValue = SessionTokens.hash(refreshToken)
    val now = nowLocalDateTime()
    val existing =
        transaction {
            OidcIssuedTokenTable
                .selectAll()
                .where {
                    (OidcIssuedTokenTable.refreshTokenHash eq refreshHashValue) and
                        OidcIssuedTokenTable.revokedAt.isNull() and
                        (OidcIssuedTokenTable.refreshExpiresAt greater now)
                }.singleOrNull()
        }
    if (existing == null) {
        // Reuse detection (RFC 9700 SS4.14.2): a hash match against an ALREADY-REVOKED row means
        // this exact refresh token was legitimately rotated away earlier and is now being replayed
        // -- by the original holder if it lost track of the rotation response, or by an attacker
        // who stole the token before it was ever rotated. Either way this is the signal a stolen
        // token has surfaced, so the entire chain for that (member, client) pair is revoked as a
        // precaution rather than silently returning the same generic "invalid_grant" a merely
        // expired/unknown token would get -- this bounds the blast radius of a leaked refresh
        // token to "usable once more after theft, then the whole grant dies," instead of "usable
        // by the thief indefinitely as long as they keep rotating it themselves."
        val revokedMatch =
            transaction {
                OidcIssuedTokenTable
                    .selectAll()
                    .where { OidcIssuedTokenTable.refreshTokenHash eq refreshHashValue }
                    .singleOrNull()
            }
        if (revokedMatch != null && revokedMatch[OidcIssuedTokenTable.revokedAt] != null) {
            val victimMemberId = revokedMatch[OidcIssuedTokenTable.memberId]
            val victimClientRegistrationId = revokedMatch[OidcIssuedTokenTable.clientRegistrationId]
            transaction {
                OidcIssuedTokenTable.update({
                    (OidcIssuedTokenTable.memberId eq victimMemberId) and
                        (OidcIssuedTokenTable.clientRegistrationId eq victimClientRegistrationId) and
                        OidcIssuedTokenTable.revokedAt.isNull()
                }) { it[revokedAt] = now }
            }
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
                memberId = victimMemberId,
                remoteParty = clientId,
                reason = "REFRESH_TOKEN_REUSE_DETECTED",
            )
        } else {
            OidcLoginAuditRecorder.record(
                eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
                remoteParty = clientId,
                reason = "INVALID_OR_EXPIRED_REFRESH_TOKEN",
            )
        }
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_grant")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }
    // A refresh token minted for client A must never be redeemable by client B.
    if (existing[OidcIssuedTokenTable.clientRegistrationId] != clientRegistrationId) {
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
            memberId = existing[OidcIssuedTokenTable.memberId],
            remoteParty = clientId,
            reason = "CLIENT_MISMATCH",
        )
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_grant")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }

    // V1.9.86 (RFC 8707): a presented resource must match the grant's bound resource. Checked
    // before rotation so a mismatching request neither rotates nor revokes anything.
    val requestedResource = form["resource"]?.trim()?.takeUnless { it.isBlank() }
    if (requestedResource != null && requestedResource != existing[OidcIssuedTokenTable.resource]) {
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
            memberId = existing[OidcIssuedTokenTable.memberId],
            remoteParty = clientId,
            reason = "RESOURCE_MISMATCH",
        )
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_target")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }

    // Rotation: the old refresh token is revoked, a fresh access+refresh pair is minted --
    // standard refresh-token-rotation hygiene against replay of a stolen refresh token.
    transaction {
        OidcIssuedTokenTable.update({ OidcIssuedTokenTable.id eq existing[OidcIssuedTokenTable.id] }) { it[revokedAt] = now }
    }
    issueTokens(
        call = call,
        clientRegistrationId = clientRegistrationId,
        clientId = clientId,
        memberId = existing[OidcIssuedTokenTable.memberId],
        scope = existing[OidcIssuedTokenTable.scope],
        nonce = null,
        // Welle V1.8.1 -- resource/connectionLabel are carried over from the EXISTING token row,
        // never re-derived from the refresh_token request (the request carries neither).
        resource = existing[OidcIssuedTokenTable.resource],
        connectionLabel = existing[OidcIssuedTokenTable.connectionLabel],
    )
}

private suspend fun issueTokens(
    call: io.ktor.server.application.ApplicationCall,
    clientRegistrationId: Uuid,
    clientId: String,
    memberId: Uuid,
    scope: String,
    nonce: String?,
    resource: String?,
    connectionLabel: String?,
) {
    // Welle V1.8.1 MCP-Server -- the block-check gate also runs on every refresh, not just the
    // initial grant, so flipping the member's own kill-switch takes effect on the very next
    // refresh even if McpTokenRevoker's own bulk-revoke somehow missed a token (defense in depth).
    val issuedTokenScopeSet = scope.split(" ").filter { it.isNotBlank() }.toSet()
    if (OidcScopes.isMcpScopeSet(issuedTokenScopeSet) && McpMemberBlockStore.isBlocked(memberId = memberId)) {
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_grant")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }
    val memberRow = transaction { MemberTable.selectAll().where { MemberTable.id eq memberId }.singleOrNull() }
    val signingKey = transaction { loadSigningKeyRow() }
    if (memberRow == null || signingKey == null) {
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
            memberId = memberId,
            remoteParty = clientId,
            reason = "MEMBER_OR_SIGNING_KEY_MISSING",
        )
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "server_error")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.InternalServerError,
        )
        return
    }
    // V0.11.0 security fix -- the single most severe gap the FRIEND wave forced into the open: this
    // OP issued ID tokens (an outward-facing "this member is a GUEST of a trusted org" federation
    // credential) with NO membership-status gate at all. Before FRIEND existed this already let any
    // logged-in APPLICATION/GUEST caller federate outward; a self-service FRIEND account would have
    // turned this endpoint into an open identity-laundering service -- anyone self-registers as
    // FRIEND here, then walks into any federated partner org as "a GUEST from a trusted home
    // server". Checked on EVERY call to issueTokens -- i.e. both the authorization_code grant AND
    // the refresh_token grant (the latter re-issues from a stored memberId without otherwise
    // re-validating the subject, see the refresh_token grant handler above), so a status change
    // between grants (e.g. leaveMembership) takes effect on the very next refresh.
    if (memberRow[MemberTable.status] !in MemberStatusSets.ORGANIZATION_MEMBER) {
        OidcLoginAuditRecorder.record(
            eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUE_FAILED,
            memberId = memberId,
            remoteParty = clientId,
            reason = "MEMBER_NOT_ORGANIZATION_MEMBER",
        )
        call.respondText(
            OIDC_JSON.encodeToString(OidcTokenErrorDto.serializer(), OidcTokenErrorDto(error = "invalid_grant")),
            contentType = io.ktor.http.ContentType.Application.Json,
            status = HttpStatusCode.BadRequest,
        )
        return
    }

    val now = Clock.System.now()
    val claimsBuilder =
        JWTClaimsSet
            .Builder()
            .issuer(FederationConfig.publicBaseUrl)
            .subject(memberId.toString())
            .audience(clientId)
            .claim("name", memberRow[MemberTable.displayName])
            .claim("preferred_username", memberRow[MemberTable.displayName])
            .claim("homeserver_url", FederationConfig.publicBaseUrl)
            .claim("membership_status", memberRow[MemberTable.status].name)
            .issueTime(OidcJwt.toJavaDate(now))
            .expirationTime(OidcJwt.toJavaDate(now + ACCESS_TOKEN_TTL))
    if (nonce != null) claimsBuilder.claim("nonce", nonce)
    val idToken = OidcJwt.sign(claimsSet = claimsBuilder.build(), kid = signingKey.kid, privateKeyPem = signingKey.privateKeyPem)

    val rawAccessToken = SessionTokens.newRawToken()
    val rawRefreshToken = SessionTokens.newRawToken()
    val nowLocal = nowLocalDateTime()
    // Welle V1.8.1 -- an MCP grant's refresh token lives longer than a guest-federation one (an
    // agent connection is meant to persist across sessions); the access token TTL is unchanged
    // for both.
    val refreshTtl = if (OidcScopes.isMcpScopeSet(issuedTokenScopeSet)) MCP_REFRESH_TOKEN_TTL else REFRESH_TOKEN_TTL
    transaction {
        OidcIssuedTokenTable.insert {
            it[id] = Uuid.random()
            it[OidcIssuedTokenTable.clientRegistrationId] = clientRegistrationId
            it[OidcIssuedTokenTable.memberId] = memberId
            it[accessTokenHash] = SessionTokens.hash(rawAccessToken)
            it[refreshTokenHash] = SessionTokens.hash(rawRefreshToken)
            it[OidcIssuedTokenTable.scope] = scope
            it[issuedAt] = nowLocal
            it[accessExpiresAt] = plus(start = nowLocal, duration = ACCESS_TOKEN_TTL)
            it[refreshExpiresAt] = plus(start = nowLocal, duration = refreshTtl)
            it[revokedAt] = null
            it[OidcIssuedTokenTable.resource] = resource
            it[OidcIssuedTokenTable.connectionLabel] = connectionLabel
        }
    }
    OidcLoginAuditRecorder.record(eventType = OidcLoginEventType.ISSUER_TOKEN_ISSUED, memberId = memberId, remoteParty = clientId)
    call.response.header(HttpHeaders.CacheControl, "no-store")
    call.response.header(HttpHeaders.Pragma, "no-cache")
    call.respondText(
        text =
            OAUTH_RESPONSE_JSON.encodeToString(
                OidcTokenResponseDto.serializer(),
                OidcTokenResponseDto(
                    access_token = rawAccessToken,
                    token_type = "Bearer",
                    expires_in = ACCESS_TOKEN_TTL.inWholeSeconds,
                    refresh_token = rawRefreshToken,
                    id_token = idToken,
                    scope = scope,
                ),
            ),
        contentType = io.ktor.http.ContentType.Application.Json,
    )
}

private suspend fun fetchDiscoveryDocument(homeServer: String): OidcDiscoveryDto? =
    runCatching {
        val discoveryUrl = "$homeServer/.well-known/openid-configuration"
        val target = requireSafeFederationUrl(urlString = discoveryUrl)
        federationHttpClient(target).use { client ->
            val response = client.get(discoveryUrl)
            if (!response.status.isSuccess()) return@use null
            val bytes = response.readCappedFederationBodyOrNull() ?: return@use null
            runCatching { OIDC_JSON.decodeFromString(OidcDiscoveryDto.serializer(), bytes.toString(Charsets.UTF_8)) }.getOrNull()
        }
    }.getOrNull()

/** V1.9.258 -- what the home-server form POSTed: free text, an accepted choice of the partner list, a refused one, or nothing. */
private sealed interface RpLoginInput {
    data class FreeText(
        val raw: String,
    ) : RpLoginInput

    data class Choice(
        val host: String,
    ) : RpLoginInput

    data class RejectedChoice(
        val raw: String,
    ) : RpLoginInput

    data object Missing : RpLoginInput
}

private const val RP_CHOICE_AUDIT_MAX_CHARS = 253

/**
 * Free text ALWAYS wins. A choice must be an exact member of the current partner list (and the list must not have been hidden meanwhile);
 * an accepted choice becomes `https://<host>` and then runs through the very same normalisation, discovery and SSRF checks as free text.
 */
private fun resolveRpLoginInput(form: Parameters): RpLoginInput {
    val free = form["home_server"]?.trim()
    if (!free.isNullOrBlank()) return RpLoginInput.FreeText(free)
    val rawChoice = form["partner_host"]?.trim()
    if (rawChoice.isNullOrBlank()) return RpLoginInput.Missing
    return PartnerLoginChoices.acceptChoice(raw = rawChoice)?.let { RpLoginInput.Choice(it) } ?: RpLoginInput.RejectedChoice(rawChoice)
}

/** Normalizes free-text user input to a bare `https://host[:port]` origin -- strips path/query/fragment (WebFinger discovery deferred, plain-domain input only, per concept). `null` if unparseable or not resolvable to an HTTPS origin. */
private fun normalizeHomeServerOrigin(input: String): String? {
    val candidate = if (input.contains("://")) input else "https://$input"
    val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.host.isNullOrBlank()) return null
    val portSuffix = if (uri.port in 1..65535) ":${uri.port}" else ""
    return "https://${uri.host}$portSuffix"
}

private fun buildRedirectUrl(
    redirectUri: String,
    params: Map<String, String>,
): String {
    val separator = if (redirectUri.contains("?")) "&" else "?"
    val query = params.entries.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, "UTF-8")}" }
    return "$redirectUri$separator$query"
}

/**
 * Welle V1.9.135 -- every text of the OIDC relying-party error page. An enum on purpose: the page can only ever show one of
 * these fixed constants, so no user-controlled value (the home-server address, a token claim) can be reflected into it.
 */
private enum class OidcLoginError(
    val text: String,
) {
    INVALID_HOME_SERVER("Die Heimatserver-Adresse ist ungültig."),
    DISCOVERY_FAILED("Die Anmeldekonfiguration des Heimatservers konnte nicht abgerufen werden."),
    ISSUER_MISMATCH("Der Heimatserver hat widersprüchliche Angaben zu seiner Identität gemacht."),
    REGISTRATION_FAILED("Die Registrierung beim Heimatserver ist fehlgeschlagen."),
    INVALID_ATTEMPT("Der Anmeldeversuch ist ungültig oder abgelaufen."),
    NOT_COMPLETED("Die Anmeldung wurde nicht abgeschlossen."),
    CODE_EXCHANGE_FAILED("Der Autorisierungscode konnte nicht eingelöst werden."),
    JWKS_FAILED("Die Signaturschlüssel des Heimatservers konnten nicht abgerufen werden."),
    UNKNOWN_KEY("Unbekannter Signaturschlüssel."),
    TOKEN_VERIFICATION_FAILED("Die Signatur der Anmeldung konnte nicht geprüft werden."),
    MISSING_SUBJECT("Die Anmeldung enthält kein Subjekt."),
    IDENTITY_ALREADY_LINKED("Diese Identität ist bereits mit einem anderen Konto verknüpft."),
}

/** The one place an OIDC error page is answered -- exactly one header application per response. */
private suspend fun ApplicationCall.respondAuthErrorPage(
    error: OidcLoginError,
    status: HttpStatusCode,
    branding: ResolvedBranding,
    baseUrl: String,
) {
    applyAuthPageHeaders(formAction = AuthFormAction.SELF, imgSrcSelf = branding.servesAnyLogo)
    respondText(
        authErrorPageHtml(message = error.text, branding = branding, baseUrl = baseUrl),
        contentType = io.ktor.http.ContentType.Text.Html,
        status = status,
    )
}

internal fun consentPageHtml(
    clientName: String,
    scopes: Set<String>,
    clientId: String,
    redirectUri: String,
    scopeParam: String,
    state: String,
    codeChallenge: String,
    nonce: String,
    branding: ResolvedBranding,
    baseUrl: String,
): String {
    // Same filtering the MCP consent page applies to the self-declared client name (control characters, 80 characters).
    val shownName = clientName.filterNot { it.isISOControl() }.take(80)
    val host = redirectHostOrNull(redirectUri)
    return renderAuthPage(title = "Gastzugang genehmigen", branding = branding, baseUrl = baseUrl) {
        h1 { +"$shownName möchte auf Ihre Lapis-Cloud-Identität zugreifen" }
        if (host != null) {
            p(classes = "auth-redirect") {
                +"Sie werden danach zu "
                strong { +host }
                +" weitergeleitet."
            }
        }
        p { +"Angeforderte Berechtigungen:" }
        ul(classes = "auth-scopes") {
            scopes.forEach { scope -> li { code { +scope } } }
        }
        form(action = "/federation/oidc/authorize/consent", method = FormMethod.post) {
            hiddenField(name = "client_id", value = clientId)
            hiddenField(name = "redirect_uri", value = redirectUri)
            hiddenField(name = "scope", value = scopeParam)
            hiddenField(name = "state", value = state)
            hiddenField(name = "code_challenge", value = codeChallenge)
            hiddenField(name = "nonce", value = nonce)
            authActions {
                button(type = ButtonType.submit, classes = "auth-primary") {
                    name = "decision"
                    value = "allow"
                    +"Erlauben"
                }
                button(type = ButtonType.submit, classes = "auth-secondary") {
                    name = "decision"
                    value = "deny"
                    +"Ablehnen"
                }
            }
        }
    }
}

/** V1.9.258 -- the partner choice of the guest sign-in page: the filtered list, how many exist in all, and the pre-selected host. */
internal data class RpPartnerPicker(
    val result: PartnerLoginFilterResult,
    val totalAvailable: Int,
    val selectedHost: String?,
)

internal fun rpLoginFormHtml(
    branding: ResolvedBranding,
    baseUrl: String,
    picker: RpPartnerPicker? = null,
): String =
    renderAuthPage(title = "Gastzugang: mit Ihrem Heimatserver anmelden", branding = branding, baseUrl = baseUrl) {
        h1 { +"Gastzugang: mit Ihrem Heimatserver anmelden" }
        if (picker == null) {
            p { +"Geben Sie die Adresse des Lapis-Cloud-Servers ein, bei dem Sie Mitglied sind." }
        } else {
            p { +"Wählen Sie den Lapis-Cloud-Server, bei dem Sie Mitglied sind, aus der Liste oder geben Sie seine Adresse ein." }
            rpPartnerSearchForm(picker)
        }
        form(action = "/federation/oidc/rp/login", method = FormMethod.post) {
            val hasSelect = picker != null && picker.result.shown.isNotEmpty()
            if (picker != null && hasSelect) rpPartnerSelect(picker)
            div(classes = "auth-field") {
                label {
                    htmlFor = "home_server"
                    +"Heimatserver-Adresse"
                }
                input(type = InputType.url, name = "home_server") {
                    id = "home_server"
                    // With a list the free text alone need not be filled in: the choice may be enough.
                    required = !hasSelect
                    autoComplete = "url"
                    placeholder = "https://ihr-heimatserver.example"
                }
            }
            authActions {
                button(type = ButtonType.submit, classes = "auth-primary") { +"Weiter" }
                a(href = baseUrl, classes = "auth-secondary") { +"Abbrechen" }
            }
        }
    }

/** A SEPARATE GET form: Enter in the search box must never submit the sign-in. */
private fun FlowContent.rpPartnerSearchForm(picker: RpPartnerPicker) {
    val result = picker.result
    form(action = "/federation/oidc/rp/login", method = FormMethod.get) {
        attributes["role"] = "search"
        div(classes = "auth-field") {
            label {
                htmlFor = "partner_q"
                +"Server suchen"
            }
            input(type = InputType.search, name = "q") {
                id = "partner_q"
                attributes["maxlength"] = PartnerLoginChoices.MAX_QUERY_CODEPOINTS.toString()
                result.query?.let { value = it }
            }
        }
        picker.selectedHost?.let { hiddenField(name = "partner", value = it) }
        authActions {
            button(type = ButtonType.submit, classes = "auth-secondary") { +"Suchen" }
        }
    }
    val query = result.query
    if (query != null) {
        p {
            id = "partner_result"
            if (result.totalMatches == 0) {
                +"Keine Treffer für „$query“. Prüfen Sie die Schreibweise oder geben Sie die Adresse unten ein. "
                a(href = "/federation/oidc/rp/login") { +"Suche zurücksetzen" }
            } else {
                +"${result.totalMatches} Treffer für „$query“"
            }
        }
    }
    if (result.capped) {
        p {
            +(
                "Es werden die ersten ${PartnerLoginChoices.MAX_CHOICES} von ${result.totalMatches} Servern angezeigt. " +
                    "Grenzen Sie die Suche ein."
            )
        }
    }
}

private fun partnerOptionText(choice: PartnerLoginChoice): String =
    choice.label + (choice.countryCode?.let { " – ${CountryDisplayNames.germanName(it)}" } ?: "")

private fun FORM.rpPartnerSelect(picker: RpPartnerPicker) {
    h2 { +"Server auswählen" }
    div(classes = "auth-field") {
        label {
            htmlFor = "partner_host"
            +"Server"
        }
        select {
            id = "partner_host"
            name = "partner_host"
            attributes["aria-describedby"] = if (picker.result.query != null) "partner_host_hint partner_result" else "partner_host_hint"
            option {
                value = ""
                +"– Server wählen –"
            }
            // V1.9.357: groups only when both kinds are shown, else a flat list. No flags inside a select.
            val groups = picker.result.shown.groupBy { it.kind }
            if (groups.size > 1) {
                groups.forEach { (kind, choices) ->
                    optGroup(label = if (kind == PartnerServerKind.PARTNER) "Partnerserver" else "Fremdserver") {
                        choices.forEach { choice ->
                            option {
                                value = choice.host
                                selected = choice.host == picker.selectedHost
                                +partnerOptionText(choice)
                            }
                        }
                    }
                }
            } else {
                picker.result.shown.forEach { choice ->
                    option {
                        value = choice.host
                        selected = choice.host == picker.selectedHost
                        +partnerOptionText(choice)
                    }
                }
            }
        }
    }
    p {
        id = "partner_host_hint"
        +"Ihre Anmeldung erfolgt auf dem gewählten Server, nicht hier. Nicht jeder Server erlaubt die Anmeldung von Gästen; "
        +"in diesem Fall erscheint die bekannte Fehlerseite."
    }
    p { +"oder" }
    h2 { +"Andere Adresse eingeben" }
}

private fun appendRpBindingCookie(
    call: io.ktor.server.application.ApplicationCall,
    state: String,
) {
    // SameSite=Lax, not Strict: the callback is a cross-site top-level GET from the home server.
    call.response.cookies.append(
        Cookie(
            name = OIDC_RP_BINDING_COOKIE_NAME,
            value = state,
            encoding = CookieEncoding.URI_ENCODING,
            maxAge = RP_LOGIN_ATTEMPT_TTL.inWholeSeconds.toInt(),
            path = "/",
            secure = true,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private fun expireRpBindingCookie(call: io.ktor.server.application.ApplicationCall) {
    call.response.cookies.append(
        Cookie(
            name = OIDC_RP_BINDING_COOKIE_NAME,
            value = "",
            encoding = CookieEncoding.URI_ENCODING,
            maxAge = 0,
            path = "/",
            secure = true,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private fun nowLocalDateTime(): LocalDateTime = DbClock.nowLocalDateTime(TimeZone.UTC)

private fun plus(
    start: LocalDateTime,
    duration: kotlin.time.Duration,
): LocalDateTime = (start.toInstant(TimeZone.UTC) + duration).toLocalDateTime(TimeZone.UTC)
