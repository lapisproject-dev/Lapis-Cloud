package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

// RegionalChapterRefDto lives in RegionalChapter.kt (same package) -- see [SessionInfoDto
// .ownRegionalChapter]/[.chapterScope] KDoc.

/**
 * "Whoami" projection of the caller's currently resolved session (V0.7.1 Authentifizierung) --
 * see [network.lapis.cloud.shared.rpc.IAuthService.getSessionInfo]. Deliberately minimal: just
 * enough for a client to display "logged in as X (role)" and know when its session will expire --
 * NOT a full [MemberDto] (no email/address/beneficial-owner fields here; use
 * [network.lapis.cloud.shared.rpc.IMemberService.getCurrentMember] for that).
 *
 * [isGuest] and [homeserverUrl] (V0.8.4 Guest Badge) exist specifically so a client can render a
 * federated OIDC guest indicator -- not a step toward turning this into a full profile DTO.
 * [homeserverUrl] is `null` for a non-guest session and always non-null for a genuine guest
 * session (every `GUEST` member has a 1:1 row in
 * `network.lapis.cloud.server.db.generated.OidcGuestProfileTable`, populated at guest
 * login/refresh -- see `network.lapis.cloud.server.federation.OidcGuestMemberStore`).
 *
 * [status] (V0.11.0) is the caller's real [MemberStatus] -- added so client-side navigation gating
 * (hiding governance/accounting/LTR/documents/mailing entries for a [MemberStatus.FRIEND]) can be
 * driven from this one field rather than a new, independently-derived client-side boolean.
 * Defaults to [MemberStatus.ACTIVE] so every pre-existing construction site of this DTO stays
 * source-compatible without silently mis-describing a non-member session.
 *
 * [aiAssistantEnabled] (V1.6.1) tells the client whether the optional AI assistance layer is
 * operational on this server (`LAPIS_AI_ENABLED` + complete provider profile) so it can decide
 * whether the "Fragen zur Satzung" entry belongs in the navigation without an always-on probe
 * endpoint. Defaults to `false` -- feature off is the default everywhere, including every
 * pre-existing construction site.
 *
 * [keycloakMode] (V1.7.2 sub-wave 2a "Keycloak als externe Benutzerverwaltung -- UI") mirrors this
 * deployment's `keycloakConfig.enabled` -- lets an already-authenticated client decide, for
 * example, whether to offer a local "change password" action at all (a member whose login is
 * Keycloak-managed has no usable local password to change, see
 * [network.lapis.cloud.shared.rpc.IAuthService.changePassword] KDoc). Same idiom as
 * [aiAssistantEnabled]: defaults to `false` so every pre-existing construction site stays
 * source-compatible. The pre-login equivalent (before any session/RPC call exists) is the
 * `keycloakMode` field `network.lapis.cloud.server.branding.BrandingHtml.inject` writes into the
 * `id="lapis-brand"` payload -- deliberately two separate carriers for the SAME underlying
 * `keycloakConfig.enabled` value, one for each side of the "before vs. after login" boundary.
 *
 * [mcpEnabled]/[mcpWriteEnabled] (Welle V1.8.2b) mirror `McpConfig.isOperational`/
 * `.isWriteOperational` -- same "defaults to false, feature off everywhere pre-existing" idiom as
 * [aiAssistantEnabled]. [mcpEnabled] alone gates whether the client's "KI-Entwürfe" navigation
 * entry appears at all ([mcpWriteEnabled] `false` never hides it -- existing drafts stay reachable,
 * see `client.NavVisibility.showsAiDrafts` KDoc); [mcpWriteEnabled] additionally lets
 * `AiDraftsScreen` show an operator-disabled banner instead of silently offering a "create" action
 * that no longer exists anywhere for this session to trigger in the first place.
 */
@Serializable
data class SessionInfoDto(
    val memberId: String,
    val displayName: String,
    val role: AccountRole,
    val expiresAt: LocalDateTime,
    val isGuest: Boolean = false,
    val homeserverUrl: String? = null,
    val status: MemberStatus = MemberStatus.ACTIVE,
    val aiAssistantEnabled: Boolean = false,
    val keycloakMode: Boolean = false,
    val mcpEnabled: Boolean = false,
    val mcpWriteEnabled: Boolean = false,
    /**
     * Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" -- `true` iff at least one
     * `regional_chapter` row exists on this server, so the client can decide whether the
     * "Landesverbände"/"Mein Landesverband" navigation entries are shown at all. Defaults to
     * `false`, same "feature off everywhere pre-existing" idiom as [aiAssistantEnabled].
     */
    val regionalChaptersExist: Boolean = false,
    /** Welle V1.9.13 -- the caller's OWN chapter assignment (`member.regional_chapter_id`), resolved for "Meine Daten" display. `null` if unassigned or no chapters exist. */
    val ownRegionalChapter: RegionalChapterRefDto? = null,
    /**
     * Welle V1.9.13 -- non-`null` iff the caller currently holds an ACTIVE regional-chapter-
     * officer grant (`network.lapis.cloud.server.security.RegionalChapterVisibility.Chapter`) --
     * drives the "Mein Landesverband" (chapter-scoped roster) navigation entry. A BOARD/ADMIN/
     * TREASURER caller (whose [RegionalChapterVisibility] is always `All`) never has this set,
     * even if they separately hold a grant -- see that sealed interface's own KDoc "role always
     * wins first".
     */
    val chapterScope: RegionalChapterRefDto? = null,
    /**
     * V1.9.289 (R4a) -- the chapters for which the caller currently holds an ACTIVE chapter-treasurer grant (and is an organization member).
     * Empty for everyone else. A BOARD/TREASURER/ADMIN never gets entries here: the role wins first. Drives the restricted bookkeeping and
     * report navigation; the server enforces every restriction.
     */
    val chapterTreasurerScopes: List<RegionalChapterRefDto> = emptyList(),
    /**
     * Welle V1.9.38 "Einheitliche Zeitzonen" -- the organization's IANA zone id. The client displays every
     * class-A system timestamp (stored as UTC) in this zone. Defaulted for serialization compatibility
     * between an old client and a new server and vice versa.
     */
    val organizationTimeZone: String = "Europe/Berlin",
    /**
     * Welle V1.9.121 -- ISO 3166-1 alpha-2 code of the organization's country (recognised from `OrganizationSettings.country`, `null` when
     * the text names no single country). The country lists pin this country on top. Defaulted for old/new client and server compatibility.
     */
    val organizationCountryCode: String? = null,
    /**
     * Welle V1.9.225 -- `OrganizationSettings.isPoliticalParty` of this server. Only decides whether the client OFFERS the "Rechenschaftsbericht
     * (PartG)" navigation entry; the server enforces the switch and the role on every call. Defaulted for old/new client and server compatibility.
     */
    val politicalParty: Boolean = false,
    /**
     * Welle V1.9.298 -- `member.voting_right` of the caller, read fresh. Drives ONLY the notice that replaces the vote button; the server enforces the
     * voting right on every ballot. Defaulted for old/new client and server compatibility.
     */
    val votingRight: Boolean = true,
    /** V155 -- the caller holds the administrator right. [role] stays the EFFECTIVE role (ADMIN when this is true) so every client gate keeps working. */
    val isAdmin: Boolean = false,
    /** V155 -- the stored base role (never ADMIN); `null` from a server that predates the flag. */
    val baseRole: AccountRole? = null,
    /** V156 -- `votingRight` is `false` only because `LAPIS_REQUIRE_EXTERNAL_ID_FOR_VOTING` is on and no external member id is stored. Drives the wording of the notice. */
    val votingSuspendedForMissingExternalId: Boolean = false,
    /**
     * V1.9.373 -- the instance switch `organization_settings.meeting_series_enabled` (meeting series). Only decides whether the client OFFERS the
     * series setup; the server refuses every series write while it is off. Carried here because the committee leadership and the minute takers
     * may not read the organisation settings. Defaulted for old/new client and server compatibility.
     */
    val meetingSeriesEnabled: Boolean = false,
    /**
     * V1.9.376 -- the instance switch for the invitation by e-mail is on AND the statute acknowledgement exists (the server dispatches only then).
     * Decides whether the series form may offer the automatic dispatch. Defaulted for old/new client and server compatibility.
     */
    val meetingInvitationMailReady: Boolean = false,
    /** V1.9.380 -- the instance switch `organization_settings.group_chat_enabled`. Only decides whether the client OFFERS the group chats. Defaulted for old/new client and server compatibility. */
    val groupChatEnabled: Boolean = false,
    /** V1.9.396 -- the instance switches, only so that the client can explain why nothing arrives. Defaulted for old/new compatibility. */
    val decisionNoticesEnabled: Boolean = false,
    val appointmentRemindersEnabled: Boolean = false,
    /** V1.9.400 -- the caller's usable cash audit grants; only decides what the client offers, the server checks every call. */
    val cashAuditGrants: List<CashAuditGrantRefDto> = emptyList(),
    /**
     * V1.9.403: `false` when this account cannot confirm with a password (no local password, or Keycloak without emergency login), so the
     * consequential administration functions are unavailable. Defaults to `true` (an older server says nothing: the confirmation dialog then
     * answers itself).
     */
    val stepUpAvailable: Boolean = true,
)
