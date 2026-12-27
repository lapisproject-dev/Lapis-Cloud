package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import network.lapis.cloud.server.accounting.audit.CashAuditAccess
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.OidcGuestProfileTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.RegionalChapterTable
import network.lapis.cloud.server.federation.OidcBackChannelLogoutNotifier
import network.lapis.cloud.server.governance.invitation.MeetingInvitationMailSwitch
import network.lapis.cloud.server.governance.series.MeetingSeriesSwitch
import network.lapis.cloud.server.groupchat.GroupChatSwitch
import network.lapis.cloud.server.keycloak.KeycloakConfig
import network.lapis.cloud.server.member.LegacyCountryDictionary
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.notice.NotificationSwitch
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.PasswordHasher
import network.lapis.cloud.server.security.PasswordPolicy
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.activeChapterTreasurerIds
import network.lapis.cloud.server.security.extractSessionToken
import network.lapis.cloud.server.security.memberVisibility
import network.lapis.cloud.server.security.resolveChapterScopeRef
import network.lapis.cloud.server.security.resolveChapterTreasurerRefs
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CashAuditGrantRefDto
import network.lapis.cloud.shared.domain.RegionalChapterRefDto
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.IAuthService
import network.lapis.cloud.shared.rpc.InvalidPasswordException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.minutes

/**
 * V0.7.1 Authentifizierung -- self-service password management for an already-authenticated
 * member. See [IAuthService] KDoc for why login/logout live outside this RPC interface.
 */
class AuthService internal constructor(
    private val call: ApplicationCall,
    /**
     * V1.6.1: whether the optional AI assistance layer is operational on this server (feeds
     * [SessionInfoDto.aiAssistantEnabled]). Defaults to `false` -- feature off everywhere unless
     * `Application.kt` passes the real value.
     */
    private val aiAssistantEnabled: Boolean = false,
    /**
     * V1.7.2 sub-wave 2a -- default-constructs its own [KeycloakConfig.load] like
     * [network.lapis.cloud.server.rpc.RegistrationService]'s own `keycloakConfig` parameter does,
     * so existing call sites/tests that don't pass one keep working unchanged. Feeds
     * [SessionInfoDto.keycloakMode] (via `.enabled`, not `.isOperational` -- see that field's own
     * KDoc "why `.enabled` is safe": `KeycloakStartupCheck` fails the whole process at startup if
     * `enabled=true` but the configuration is incomplete, so by the time any request is served here
     * `enabled=true` already implies `isOperational=true`) and gates [changePassword] below (a
     * non-ADMIN member whose login is Keycloak-managed has no usable local password to change once
     * Keycloak mode is on -- same "reject a dead/confusing local-password path up front" reasoning
     * [RegistrationService]'s own `keycloakConfig.enabled` check already establishes for
     * self-registration).
     */
    private val keycloakConfig: KeycloakConfig = KeycloakConfig.load(),
    /**
     * Welle V1.8.2b -- mirrors `McpConfig.isOperational`/`.isWriteOperational` (feeds
     * [SessionInfoDto.mcpEnabled]/[SessionInfoDto.mcpWriteEnabled]). Same "defaults to false, every
     * pre-existing construction site stays source-compatible" idiom as [aiAssistantEnabled].
     */
    private val mcpEnabled: Boolean = false,
    private val mcpWriteEnabled: Boolean = false,
    /**
     * Welle V1.9.57 -- brute-force guard of [changePassword] (the current password is the one proof a stolen SESSION lacks: without
     * a limit an attacker holding a session could guess it at bcrypt speed). Keyed per member, 5 attempts per 15 minutes. MUST be a
     * singleton created in `Application.kt` -- [AuthService] is rebuilt per RPC call, so this per-call default limits nothing and
     * exists only so pre-existing test construction sites keep compiling.
     */
    private val changePasswordRateLimiter: LoginRateLimiter = LoginRateLimiter(maxFailures = 5, window = 15.minutes),
    /** V1.9.307 -- the voting-right rule behind [SessionInfoDto.votingRight]; LEGACY default for older constructions, `Application.module` passes the configured one (ExternalMemberIdWiringTripwireTest). */
    private val votingRightPolicy: VotingRightPolicy = VotingRightPolicy.LEGACY,
) : IAuthService {
    override suspend fun changePassword(
        currentPassword: String,
        newPassword: String,
    ) {
        val current = resolveCurrentMember(call)
        // V1.7.2 sub-wave 2a -- see constructor KDoc "keycloakConfig". ADMIN keeps the emergency
        // local-login path (see the vault spec's decision 3 "Notfall-Login für Admins bleibt
        // bestehen"), so ADMIN alone may still change a local password in Keycloak mode; every
        // other role is rejected before any password verification/hashing work.
        if (keycloakConfig.enabled && current.role != AccountRole.ADMIN) {
            throw ConflictException(
                "Local password changes are disabled while Keycloak login is active for this account -- " +
                    "manage your password through the external Keycloak identity provider instead.",
            )
        }
        val (storedHash, email) =
            transaction {
                (MemberTable innerJoin AccountTable)
                    .selectAll()
                    .where { MemberTable.id eq current.memberId }
                    .single()
                    .let { it[AccountTable.passwordHash] to it[MemberTable.email] }
            }
        // Welle V1.9.57 -- the attempt is reserved atomically BEFORE the bcrypt check (concurrent guesses cannot all pass); a wrong
        // password stays counted, a correct one resets the budget. Over the limit even the correct password is refused until the window
        // ends (otherwise the limiter would not stop a guess that happens to be right).
        val attemptKey = "member:${current.memberId}"
        if (!changePasswordRateLimiter.tryAcquire(attemptKey)) {
            throw ConflictException("Too many password change attempts -- try again later")
        }
        if (!PasswordHasher.verify(rawPassword = currentPassword, storedHash = storedHash)) throw InvalidPasswordException()
        changePasswordRateLimiter.reset(attemptKey)
        PasswordPolicy.validate(newPassword = newPassword, email = email)
        val newHash = PasswordHasher.hash(newPassword)
        transaction {
            AccountTable.update({ AccountTable.memberId eq current.memberId }) {
                it[passwordHash] = newHash
            }
        }
        // Every OTHER session is invalidated; the caller's own current session (which just proved
        // knowledge of currentPassword) stays valid -- see IAuthService.changePassword KDoc.
        val ownRawToken = extractSessionToken(call)
        SessionStore.revokeAllForMember(memberId = current.memberId, exceptRawToken = ownRawToken)
        // V0.8.2 OIDC-Gastzugang-Federation: best-effort courtesy notification to every RP holding
        // a live grant for this member -- see OidcBackChannelLogoutNotifier KDoc "Deliberately
        // awaited inline". Never throws -- but IS awaited inline (not backgrounded), so this call
        // adds up to federationHttpClient's per-target timeout times the number of live RP grants
        // to this RPC's latency. The local revocation above has already succeeded by this point.
        OidcBackChannelLogoutNotifier.notifyAsync(current.memberId)
    }

    /**
     * V1.9.403 -- mirrors the step-up route's "unavailable" rule (`routes.registerStepUpRoutes`): no local password, or Keycloak without
     * emergency login. Only an administrator needs it. Runs inside a transaction.
     */
    private fun stepUpAvailableFor(current: CurrentMember): Boolean {
        if (!current.isAdmin) return true
        if (keycloakConfig.enabled && !keycloakConfig.emergencyAdminLoginEnabled) return false
        return AccountTable
            .selectAll()
            .where { AccountTable.memberId eq current.memberId }
            .singleOrNull()
            ?.get(AccountTable.passwordHash) != null
    }

    override suspend fun getSessionInfo(): SessionInfoDto {
        val current = resolveCurrentMember(call)
        // Left-join onto OidcGuestProfileTable (V0.8.4 Guest Badge): yields a non-null
        // homeserverUrl for a genuine GUEST member (always has a 1:1 profile row -- see
        // OidcGuestMemberStore.resolveOrCreateGuestMember) and null for a real, non-guest member
        // (no matching row) -- no separate `if (isGuest)` branch/query needed.
        val sessionExtras =
            transaction {
                val row =
                    (MemberTable leftJoin OidcGuestProfileTable)
                        .selectAll()
                        .where { MemberTable.id eq current.memberId }
                        .single()
                // Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" -- memberVisibility MUST
                // run inside this same transaction (see its own KDoc).
                val visibility = current.memberVisibility()
                val ownChapterId = row[MemberTable.regionalChapterId]
                val ownChapter =
                    ownChapterId?.let { id ->
                        RegionalChapterTable
                            .selectAll()
                            .where { RegionalChapterTable.id eq id }
                            .singleOrNull()
                            ?.let {
                                RegionalChapterRefDto(
                                    id = it[RegionalChapterTable.id].toString(),
                                    name = it[RegionalChapterTable.name],
                                )
                            }
                    }
                SessionExtras(
                    displayName = row[MemberTable.displayName],
                    homeserverUrl = row.getOrNull(OidcGuestProfileTable.homeserverUrl),
                    ownRegionalChapter = ownChapter,
                    chapterScope = resolveChapterScopeRef(visibility),
                    chapterTreasurerScopes = resolveChapterTreasurerRefs(current.activeChapterTreasurerIds()),
                    cashAuditGrants = CashAuditAccess.activeGrantRefs(current),
                    regionalChaptersExist = RegionalChapterTable.selectAll().count() > 0,
                    organizationCountryCode =
                        (
                            LegacyCountryDictionary.resolveCountry(
                                OrganizationSettingsTable
                                    .selectAll()
                                    .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                                    .singleOrNull()
                                    ?.get(OrganizationSettingsTable.country),
                            ) as? LegacyCountryDictionary.Resolution.Recognised
                        )?.codes?.singleOrNull(),
                    politicalParty =
                        OrganizationSettingsTable
                            .selectAll()
                            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                            .singleOrNull()
                            ?.get(OrganizationSettingsTable.isPoliticalParty) ?: false,
                    votingRight = votingRightPolicy.holds(row),
                    votingSuspendedForMissingExternalId = votingRightPolicy.suspendedForMissingExternalId(row),
                    meetingSeriesEnabled = MeetingSeriesSwitch.load(),
                    meetingInvitationMailReady = MeetingInvitationMailSwitch.ready(),
                    groupChatEnabled = GroupChatSwitch.load(),
                    decisionNoticesEnabled = NotificationSwitch.decisionNoticesEnabled(),
                    appointmentRemindersEnabled = NotificationSwitch.appointmentRemindersEnabled(),
                    stepUpAvailable = stepUpAvailableFor(current),
                )
            }
        val displayName = sessionExtras.displayName
        val homeserverUrl = sessionExtras.homeserverUrl
        // Only a real, token-resolved session has a meaningful expiry -- the test-only trusted-
        // X-Member-Id fallback (see RequestContext.resolveCurrentMember KDoc) has no SessionTable
        // row at all, so expiresAt falls back to SessionStore.SESSION_TTL-from-now in that case
        // (a reasonable, harmless placeholder; that fallback path is structurally unreachable in
        // any real deployment, see AuthTestMode KDoc).
        val expiresAt =
            extractSessionToken(call)?.let { SessionStore.expiresAtOf(it) }
                ?: SessionStore.placeholderExpiry()
        return SessionInfoDto(
            memberId = current.memberId.toString(),
            displayName = displayName,
            role = current.role,
            isAdmin = current.isAdmin,
            baseRole = current.baseRole,
            expiresAt = expiresAt,
            isGuest = current.isGuest,
            homeserverUrl = homeserverUrl,
            status = current.status,
            aiAssistantEnabled = aiAssistantEnabled,
            keycloakMode = keycloakConfig.enabled,
            mcpEnabled = mcpEnabled,
            mcpWriteEnabled = mcpWriteEnabled,
            regionalChaptersExist = sessionExtras.regionalChaptersExist,
            ownRegionalChapter = sessionExtras.ownRegionalChapter,
            chapterScope = sessionExtras.chapterScope,
            chapterTreasurerScopes = sessionExtras.chapterTreasurerScopes,
            cashAuditGrants = sessionExtras.cashAuditGrants,
            organizationTimeZone = OrganizationTimeZone.current().id,
            organizationCountryCode = sessionExtras.organizationCountryCode,
            politicalParty = sessionExtras.politicalParty,
            votingRight = sessionExtras.votingRight,
            votingSuspendedForMissingExternalId = sessionExtras.votingSuspendedForMissingExternalId,
            meetingSeriesEnabled = sessionExtras.meetingSeriesEnabled,
            meetingInvitationMailReady = sessionExtras.meetingInvitationMailReady,
            groupChatEnabled = sessionExtras.groupChatEnabled,
            decisionNoticesEnabled = sessionExtras.decisionNoticesEnabled,
            appointmentRemindersEnabled = sessionExtras.appointmentRemindersEnabled,
            stepUpAvailable = sessionExtras.stepUpAvailable,
        )
    }
}

/** Welle V1.9.13 -- bundles [AuthService.getSessionInfo]'s regional-chapter-related reads (computed inside one transaction) so they can be assembled outside it without a 5-way destructuring. */
private data class SessionExtras(
    val displayName: String,
    val homeserverUrl: String?,
    val ownRegionalChapter: RegionalChapterRefDto?,
    val chapterScope: RegionalChapterRefDto?,
    val chapterTreasurerScopes: List<RegionalChapterRefDto>,
    val cashAuditGrants: List<CashAuditGrantRefDto>,
    val regionalChaptersExist: Boolean,
    val organizationCountryCode: String?,
    val politicalParty: Boolean,
    val votingRight: Boolean,
    val votingSuspendedForMissingExternalId: Boolean,
    val meetingSeriesEnabled: Boolean,
    val meetingInvitationMailReady: Boolean,
    val groupChatEnabled: Boolean,
    val decisionNoticesEnabled: Boolean,
    val appointmentRemindersEnabled: Boolean,
    val stepUpAvailable: Boolean,
)
