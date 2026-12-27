package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.AbstractServiceException
import dev.kilua.rpc.annotations.RpcServiceException
import network.lapis.cloud.shared.domain.AuctionOfferStatus

/**
 * The project's typed RPC service exceptions, defined here in `lapis-shared` (not in
 * `lapis-server`, where each used to live next to its throw site) specifically so Kilua RPC's KSP
 * processor -- which only ever runs against this module's `commonMain`/`jvm`/`js` source sets, see
 * `lapis-shared/build.gradle.kts` -- can see them on the JS target too and generate a correct
 * polymorphic serializer for them. When these classes lived in the JVM-only `lapis-server` module,
 * a JS client deserializing any RPC error response failed with a
 * `SerializationException: Serializer for subclass '<Name>' is not found in the polymorphic scope
 * of 'AbstractServiceException'` instead of receiving the typed exception -- the authorization
 * boundary itself was never affected (calls were still correctly rejected), only the error's wire
 * shape was broken. See each throw site's own KDoc (`resolveCurrentMember`/`requireRole` in
 * `RequestContext.kt`, `PasswordPolicy.validate`, `AuthService.changePassword`, etc.) for why each
 * exception is thrown; this file only holds the type declarations themselves.
 */
@RpcServiceException
class UnauthenticatedException(
    override val message: String = "Missing, invalid, or expired session",
) : AbstractServiceException()

@RpcServiceException
class ForbiddenException(
    override val message: String = "Not authorized for this operation",
) : AbstractServiceException()

@RpcServiceException
class WeakPasswordException(
    override val message: String,
) : AbstractServiceException()

@RpcServiceException
class InvalidPasswordException(
    override val message: String = "Current password is incorrect",
) : AbstractServiceException()

@RpcServiceException
class NotFoundException(
    override val message: String,
) : AbstractServiceException()

/**
 * Welle V1.9.55 -- the server could not complete the call because the database was busy (lock timeout,
 * statement timeout, idle-in-transaction timeout, deadlock or serialization failure). Synthesized by the
 * server-side `RpcErrorSanitizer`, never thrown by service code: Kilua RPC offers no hook to wrap service
 * exceptions, so the HTTP layer replaces the untyped, SQL-leaking error response with this typed one.
 * The client shows a fixed, translated "server busy, try again" toast.
 */
@RpcServiceException
class ServiceBusyException(
    override val message: String = "",
) : AbstractServiceException()

/**
 * V1.9.366: `joinTable` at an occupied table while knocking is on. A type of its own (not a [ConflictException] with a magic message): the
 * client never reads exception text, and it must tell "knock first" from "seat taken".
 */
@RpcServiceException
class KnockRequiredException(
    override val message: String = "Knock required",
) : AbstractServiceException()

@RpcServiceException
class ConflictException(
    override val message: String,
) : AbstractServiceException()

/**
 * V1.9.233 -- a direct message could not be sent because of its ATTACHMENTS (an id that is unknown, foreign, expired, already sent or
 * addressed to someone else, too many or too large files, a duplicate name). A distinct type because Kilua RPC transmits only the
 * exception TYPE (see [MemberEmailInUseException]): a plain [ConflictException] would also cover a bad body, a send to oneself or a
 * recipient who can no longer receive messages, and the client could not tell "upload the files again" from those.
 */
@RpcServiceException
class DirectMessageAttachmentsUnavailableException(
    override val message: String = "Attachments are not available",
) : AbstractServiceException()

/**
 * V1.9.236 -- the agenda marker of a running meeting was moved by someone else between the caller's reading and its move. A distinct
 * type because Kilua RPC transmits only the exception TYPE (see [MemberEmailInUseException]): the client could not tell this stale-view
 * case from any other [ConflictException] by inspecting the message, which is always empty on the JS side.
 */
@RpcServiceException
class AgendaMovedMeanwhileException(
    override val message: String = "agenda moved meanwhile",
) : AbstractServiceException()

@RpcServiceException
class BadRequestException(
    override val message: String,
) : AbstractServiceException()

/**
 * Welle V1.2.12 -- **why this is a distinct type and not just `ConflictException("A member with
 * this email already exists")`**: `AppState.guarded`'s own KDoc documents, empirically verified,
 * that Kilua RPC's polymorphic exception protocol never transmits an `AbstractServiceException`
 * subclass's own `message` across the wire -- only the subclass discriminator itself. A client
 * catching a plain `ConflictException` therefore cannot distinguish "email already taken" from
 * "reason too short" from "illegal status transition" by inspecting `e.message` (it is always
 * empty on the JS side); the only wire-visible signal is the exception's TYPE. This is the exact
 * problem [WeakPasswordException]/[InvalidPasswordException] already solved for password
 * validation -- this class follows the same established pattern: a distinct type, a
 * server-authored default message (visible to JVM-side test code calling the service directly,
 * never to the browser), and a dedicated client-side catch clause
 * (`network.lapis.cloud.client.MemberAdminGuard.memberAdminGuarded`) that shows a fixed,
 * type-appropriate German toast instead of trying to parse a message that never arrives. Thrown by
 * `network.lapis.cloud.server.member.EmailChangeService` (V1.9.56; formerly
 * `MemberService.updateMemberCoreData`) for both the pre-check and
 * the concurrent-write race backstop (same two-layer uniqueness guard
 * `RegistrationService.createMemberDirect` already establishes for the identical email-uniqueness
 * question).
 */
@RpcServiceException
class MemberEmailInUseException(
    override val message: String = "A member with this email already exists",
) : AbstractServiceException()

/**
 * Welle V1.2.12 Review Runde 3 -- see [MemberEmailInUseException] KDoc for why this is a distinct
 * type rather than a `ConflictException` message (the identical wire-transparency reasoning
 * applies here). Before this type existed, an overlong address hit a plain `ConflictException`
 * server-side, which `network.lapis.cloud.client.MemberAdminGuard.memberAdminGuarded`'s generic
 * fallback then showed as "Die Aktion steht im Konflikt mit dem aktuellen Zustand -- bitte Ansicht
 * aktualisieren" -- actively misleading for a length problem (refreshing the view fixes nothing).
 * Thrown by `network.lapis.cloud.server.rpc.MemberService.updateMemberCoreData` when the
 * normalized address exceeds `MemberTable.email`'s `VARCHAR(320)` column length (see that method's
 * own `MEMBER_EMAIL_MAX_LENGTH`-check KDoc).
 */
@RpcServiceException
class MemberEmailTooLongException(
    override val message: String = "email exceeds the maximum length",
) : AbstractServiceException()

/**
 * Welle V1.2.12 -- see [MemberEmailInUseException] KDoc for why this is a distinct type rather
 * than a `ConflictException` message. Thrown by
 * `network.lapis.cloud.server.rpc.MemberService.updateMemberRole` when the target member has no
 * `account` row at all -- the structural reality for every one of the 407 members
 * `network.lapis.cloud.server.bootstrap.MemberCsvImport` created (see `MemberAdminRowDto.role`
 * KDoc): there is no role to change, by construction, not a transient/racy condition.
 */
@RpcServiceException
class MemberHasNoAccountException(
    override val message: String = "Member has no login account -- no role to change",
) : AbstractServiceException()

/**
 * Welle V1.2.12 -- see [MemberEmailInUseException] KDoc for why this is a distinct type rather
 * than a `ConflictException` message. Thrown by
 * `network.lapis.cloud.server.rpc.MemberService.updateMemberRole`'s race-safe last-admin guard
 * (`.forUpdate()`-locked `ADMIN`-row count, see that method's own KDoc "Letzter-Admin-Schutz") --
 * genuinely reachable only through the concurrent-degradation race the guard exists to close (two
 * different ADMIN callers simultaneously demoting each other), never through a lone caller
 * demoting themselves (that path is rejected earlier, and independently, as a self-service
 * action).
 */
@RpcServiceException
class LastAdminException(
    override val message: String = "Cannot remove the last remaining ADMIN account",
) : AbstractServiceException()

/**
 * Welle V1.2.13 -- see [MemberEmailInUseException] KDoc for why this is a distinct type rather
 * than a `ConflictException` message (identical wire-transparency reasoning: Kilua RPC transmits
 * only the subclass discriminator, never the message). The structural counterpart of
 * [MemberHasNoAccountException]: thrown by
 * `network.lapis.cloud.server.rpc.MemberService.grantMemberAccount` when the target member ALREADY
 * has an `account` row -- both by the explicit pre-check and by the `uq_account_member_id`
 * unique-index race backstop (same two-layer uniqueness idiom
 * `MemberService.updateMemberCoreData` already establishes for the e-mail column).
 *
 * Also the type an ADMIN targeting their OWN member id receives: the caller necessarily has an
 * account (they authenticated with it), so `grantMemberAccount` needs no separate self-target
 * check -- see that method's own KDoc.
 */
@RpcServiceException
class MemberAlreadyHasAccountException(
    override val message: String = "Member already has a login account",
) : AbstractServiceException()

/**
 * Welle V1.3.2 "Webhooks" (ausgehend) -- see [MemberEmailInUseException] KDoc for why this is FOUR
 * distinct types rather than one `WebhookUrlRejectedException(reason: WebhookUrlRejectionReason)`:
 * the identical wire-transparency constraint applies to ANY non-discriminator field, not just
 * `message` -- Kilua RPC's polymorphic exception protocol transmits only the subclass type itself,
 * so a `reason` property would never arrive at the client either. Thrown by
 * `network.lapis.cloud.server.rpc.WebhookService.setWebhookUrl`/`.rotateWebhookSecret`... no,
 * `rotateWebhookSecret` never validates a URL -- only `setWebhookUrl`, via
 * `network.lapis.cloud.server.webhook.OutboundUrlGuard.checkWebhookUrl`'s four
 * [WebhookUrlRejectionReason] outcomes (Design-Team decision D6). The client
 * (`network.lapis.cloud.client.ApiKeysScreen`) catches each type separately and shows the
 * corresponding one of D6's four fixed German sentences -- never an IP address, hostname, or DNS
 * detail (same non-leaking discipline the guard itself enforces server-side).
 */
@RpcServiceException
class WebhookUrlNotHttpsException(
    override val message: String = "Webhook URL must use https://",
) : AbstractServiceException()

@RpcServiceException
class WebhookUrlMalformedException(
    override val message: String = "Webhook URL is not a valid URL",
) : AbstractServiceException()

@RpcServiceException
class WebhookUrlNotPubliclyRoutableException(
    override val message: String = "Webhook URL does not resolve to a publicly routable address",
) : AbstractServiceException()

@RpcServiceException
class WebhookUrlTooLongException(
    override val message: String = "Webhook URL exceeds the maximum length",
) : AbstractServiceException()

/**
 * Welle V1.4.22 "Zahlungskonto im Offene-Posten-Pfad" -- see [MemberEmailInUseException] KDoc for why
 * these are THREE distinct types rather than three `ConflictException` messages, or one exception
 * carrying a reason code: Kilua RPC's polymorphic exception protocol transmits only the subclass
 * discriminator, so neither `message` nor any other property ever reaches the browser. The exception
 * TYPE is the only stable, wire-visible marker available -- exactly the constraint
 * [WebhookUrlNotHttpsException] and friends already answer the same way.
 *
 * Found live on staging (V1.4.21): `settleOpenItem` rejected a settlement with
 * `ConflictException("no bankAccountId given and organization_settings.payment_bank_account_id is
 * not configured")`, and the treasurer saw `AppState.guarded`'s generic "Die Aktion steht im
 * Konflikt mit dem aktuellen Zustand -- bitte Ansicht aktualisieren" -- advice that fixes nothing,
 * with the actual cause (an unconfigured organization setting) nowhere on screen.
 *
 * Thrown by `network.lapis.cloud.server.rpc.OpenItemService.settleOpenItem` (no explicit
 * `bankAccountId` and no `organization_settings.payment_bank_account_id`) and
 * `.retrySettlementPosting` (which has no explicit account at all and therefore ALWAYS needs the
 * default mapping). Caught by `network.lapis.cloud.client.openItemGuarded`.
 */
@RpcServiceException
class PaymentBankAccountNotConfiguredException(
    override val message: String = "organization_settings.payment_bank_account_id is not configured",
) : AbstractServiceException()

/**
 * Welle V1.4.22 -- distinct type, see [PaymentBankAccountNotConfiguredException]. An open item whose
 * creation posting failed (`creation_journal_entry_id IS NULL`) cannot be settled: the remedy is
 * `retryOpenItemPosting`, which the generic conflict toast never mentioned. Thrown by
 * `network.lapis.cloud.server.rpc.OpenItemService.settleOpenItem`.
 */
@RpcServiceException
class OpenItemNotBookedException(
    override val message: String = "OpenItem is not booked yet -- call retryOpenItemPosting first",
) : AbstractServiceException()

/**
 * Welle V1.4.22 -- distinct type, see [PaymentBankAccountNotConfiguredException]. The settled amount
 * exceeds the item's live `openAmount`. The client pre-checks this against the row it displays, so
 * reaching the server means the displayed row is stale (a concurrent settlement) -- which is the one
 * case where "refresh the view" IS the right advice, but it has to say WHICH check failed. Thrown by
 * `network.lapis.cloud.server.rpc.OpenItemService.settleOpenItem`.
 */
@RpcServiceException
class OpenItemAmountExceedsOpenAmountException(
    override val message: String = "amount exceeds the open amount of this OpenItem",
) : AbstractServiceException()

/**
 * Welle V1.4.22, Audit-Nachtrag -- the caller-supplied (or organization-default) ledger account cannot
 * be the money side of a payment: it is inactive, not an `ASSET` account, the receivables/payables
 * collective account, or does not exist at all. Distinct type for the same wire-transparency reason as
 * [PaymentBankAccountNotConfiguredException]; without it this arrived as a plain
 * [BadRequestException], which the client can only render as "Ungültige Anfrage." -- true but useless
 * for a treasurer whose account list went stale while the dialog was open.
 *
 * **A non-existent account id is folded in deliberately.** The obvious alternative,
 * [NotFoundException], is indistinguishable on the client from "the open item was not found" (Kilua
 * RPC transmits only the type), which would be actively misleading. A malformed id string still
 * becomes a [NotFoundException] before this point (`toOpenItemUuid`, this repo's established
 * "well-formed-ness vs. semantic validity" split).
 *
 * Thrown by `network.lapis.cloud.server.rpc.OpenItemService.settleOpenItem`/`.retrySettlementPosting`
 * via their shared `requirePaymentCapableAccount`.
 */
@RpcServiceException
class PaymentAccountNotPaymentCapableException(
    override val message: String = "The chosen ledger account cannot be used as a payment account",
) : AbstractServiceException()

/**
 * Welle V1.6.1 -- the AI assistance layer is switched off (default) or not fully configured on
 * this server. A distinct type for the same wire-transparency reason as [MemberEmailInUseException]:
 * Kilua RPC transmits only the subclass discriminator, never the message.
 */
@RpcServiceException
class AiFeatureDisabledException(
    override val message: String = "AI assistance is not available on this server",
) : AbstractServiceException()

/** Welle V1.6.1 -- the caller has not opted in to the requested AI feature. Distinct type, see [AiFeatureDisabledException]. */
@RpcServiceException
class AiOptInMissingException(
    override val message: String = "Member has not opted in to AI assistance",
) : AbstractServiceException()

/**
 * Welle V1.6.1 -- only `PUBLIC_MEMBERS` documents may be released to the AI knowledge base (a
 * `BOARD_ONLY`/`ADMIN_ONLY` text would otherwise leave the server towards an external provider).
 * Distinct type, see [AiFeatureDisabledException].
 */
@RpcServiceException
class AiDocumentNotReleasableException(
    override val message: String = "Only PUBLIC_MEMBERS documents may be released to the knowledge base",
) : AbstractServiceException()

/**
 * Welle V1.8.1 "MCP-Server für Mitglieder-Agenten (Fundament, lesend)" -- the MCP layer is switched
 * off (default) on this server. Distinct type, same wire-transparency reason as
 * [AiFeatureDisabledException] -- deliberately a SEPARATE type, not a reuse of that one: MCP is its
 * own layer, decoupled from the AI-assistance layer (see `network.lapis.cloud.server.mcp
 * .McpLayerBoundary` KDoc R5).
 */
@RpcServiceException
class McpFeatureDisabledException(
    override val message: String = "MCP access is not available on this server",
) : AbstractServiceException()

/**
 * Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" -- distinct type, same wire-transparency
 * reason as [MemberEmailInUseException]: Kilua RPC never transmits an [AbstractServiceException]
 * subclass's own `message` across the wire, only the subclass discriminator itself. A plain
 * [ConflictException] would be indistinguishable, client-side, from every other conflict this
 * codebase throws -- the editor's "Vorschau"-tab specifically needs to show "Vorschau vorübergehend
 * nicht verfügbar" rather than a generic conflict toast. Thrown by
 * `network.lapis.cloud.server.rpc.ArticleService.previewArticle` once the caller's per-member
 * preview budget (30/min) is exhausted.
 */
@RpcServiceException
class RateLimitedException(
    override val message: String = "Too many requests",
) : AbstractServiceException()

/**
 * Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" -- see [MemberEmailInUseException] KDoc
 * for why this is a distinct type rather than a `ConflictException` message (identical
 * wire-transparency reasoning: Kilua RPC transmits only the subclass discriminator). Thrown by
 * `network.lapis.cloud.server.rpc.RegionalChapterService.createChapter`/`renameChapter` when the
 * normalized `name_key` already exists (case-insensitively).
 */
@RpcServiceException
class RegionalChapterNameTakenException(
    override val message: String = "A regional chapter with this name already exists",
) : AbstractServiceException()

/**
 * Welle V1.9.13 -- distinct type, see [RegionalChapterNameTakenException]. Thrown by
 * `RegionalChapterService.deleteChapter` when at least one member (any status) is still assigned
 * to the chapter, or at least one officer grant for it is still active -- the client reads the
 * actual counts from [network.lapis.cloud.shared.domain.RegionalChapterDto.assignedMemberCount]/
 * `.activeOfficerCount` (this exception's own `message` never reaches the browser).
 */
@RpcServiceException
class RegionalChapterInUseException(
    override val message: String = "Regional chapter still has assigned members or active officers",
) : AbstractServiceException()

/**
 * Welle V1.9.13 -- distinct type, see [RegionalChapterNameTakenException]. Thrown when the
 * organization-wide chapter limit
 * ([network.lapis.cloud.shared.domain.RegionalChapterRules.MAX_CHAPTERS]) or the per-chapter
 * active-officer limit ([network.lapis.cloud.shared.domain.RegionalChapterRules
 * .MAX_ACTIVE_OFFICERS_PER_CHAPTER]) would be exceeded.
 */
@RpcServiceException
class RegionalChapterLimitReachedException(
    override val message: String = "Regional chapter limit reached",
) : AbstractServiceException()

/**
 * Welle V1.9.13 -- distinct type, see [RegionalChapterNameTakenException]. "Bitte zuerst
 * Landesverband zuordnen" -- thrown by `RegistrationService.approveApplication`/
 * `.createMemberDirect`/`MemberService.updateMemberStatus` (via
 * `network.lapis.cloud.server.rpc.requireRegionalChapterBeforeActivation`) when at least one
 * regional chapter exists and the member being activated has none assigned.
 */
@RpcServiceException
class RegionalChapterRequiredException(
    override val message: String = "A regional chapter must be assigned before this member can become active",
) : AbstractServiceException()

/**
 * Welle V1.9.13 -- distinct type, see [RegionalChapterNameTakenException]. Thrown by
 * `RegionalChapterService.grantOfficer` when the target member is not [MemberStatus.ACTIVE][
 * network.lapis.cloud.shared.domain.MemberStatus.ACTIVE], is not assigned to the SAME chapter
 * being granted, or has no login account ([network.lapis.cloud.shared.domain.MemberAdminRowDto
 * .role] `== null`).
 */
@RpcServiceException
class RegionalChapterOfficerIneligibleException(
    override val message: String = "Member is not eligible for a regional-chapter-officer grant",
) : AbstractServiceException()

/**
 * V1.9.17 **probe only -- never thrown by production code** (a source-scan test in the server module fails if
 * `lapis-server/src/main` ever constructs it). It lives in `commonMain` because Kilua RPC's KSP step only registers
 * `@RpcServiceException` classes of the main source set. Its only job is to answer, by test, whether a NON-message
 * field of an exception (here [code]) survives the Kilua RPC wire -- the precondition for replacing "one exception
 * type per error" with a single coded type (see `docs/architecture/typed-conflict-errors.adoc`). Proven by
 * `CodedExceptionWireTest` (server, serialization side) and `RpcExceptionCodeWireTest` (client, decoding side).
 */
@RpcServiceException
class ProbeCodedConflictException(
    override val message: String = "",
    val code: String = "",
) : AbstractServiceException()

/**
 * Welle V1.9.18 "Verwaltung der Mitgliedschaftsstufen" -- see [MemberEmailInUseException] KDoc for
 * why this is a distinct type rather than a `ConflictException` message (Kilua RPC transmits only
 * the subclass discriminator). Thrown by `ContributionService.createMembershipTier`/
 * `updateMembershipTier` when the normalized `name_key` already belongs to another tier
 * (case-insensitively) -- both for the pre-check and for the concurrent-write race backstop.
 */
@RpcServiceException
class MembershipTierNameTakenException(
    override val message: String = "A membership tier with this name already exists",
) : AbstractServiceException()

/**
 * Welle V1.9.18 -- distinct type, see [MembershipTierNameTakenException]. Thrown by
 * `ContributionService.updateMembershipTier` when the billing interval would change while members
 * are still assigned to the tier: their already-generated contribution periods and any
 * SEPA mandate schedule are built on the old interval, so the remedy is a NEW tier, never an
 * in-place switch.
 */
@RpcServiceException
class MembershipTierIntervalLockedException(
    override val message: String = "The billing interval cannot be changed while members are assigned to this tier",
) : AbstractServiceException()

/**
 * Welle V1.9.18 -- distinct type, see [MembershipTierNameTakenException]. Thrown by
 * `MembershipTierAssignment.apply` (and therefore by every path that assigns a tier: the manual
 * assignment, the family paths and the relief execution) when the target tier is closed
 * (`active = false`). Keeping the tier, or removing it, stays allowed.
 */
@RpcServiceException
class MembershipTierClosedException(
    override val message: String = "This membership tier is closed for new assignments",
) : AbstractServiceException()

/**
 * Welle V1.9.19 "Mitglieder-Foto" -- distinct type, see [MemberEmailInUseException] (Kilua RPC
 * transmits only the subclass discriminator). Thrown by `MemberPhotoService.setOwnPhotoVisibility`
 * when a publication is requested but the member has no photo.
 */
@RpcServiceException
class MemberPhotoMissingException(
    override val message: String = "No member photo uploaded",
) : AbstractServiceException()

/**
 * Welle V1.9.19 -- distinct type. Thrown when the consent text version sent with a publication
 * request differs from [network.lapis.cloud.shared.domain.MemberPhotoRules.CONSENT_TEXT_VERSION].
 */
@RpcServiceException
class MemberPhotoConsentOutdatedException(
    override val message: String = "The consent text has changed -- please confirm again",
) : AbstractServiceException()

/**
 * Welle V1.9.19 -- distinct type. Thrown when the caller's member status is not in
 * [network.lapis.cloud.shared.domain.MemberStatusSets.MEMBER_PHOTO_ELIGIBLE].
 */
@RpcServiceException
class MemberPhotoNotEligibleException(
    override val message: String = "Member status does not allow a member photo",
) : AbstractServiceException()

/** Welle V1.9.19 -- distinct type, thrown when a member photo action exceeds its per-member rate limit. */
@RpcServiceException
class MemberPhotoRateLimitedException(
    override val message: String = "Too many member photo actions",
) : AbstractServiceException()

/**
 * Welle V1.9.20 "Öffentliche Seiten" -- distinct type (Kilua RPC transmits only the subclass
 * discriminator). Thrown by `MemberPublicProfileService.setOwnBioPublic` when a publication is
 * requested but the member has no stored short introduction.
 */
@RpcServiceException
class MemberPublicBioMissingException(
    override val message: String = "No public short introduction stored",
) : AbstractServiceException()

/** Welle V1.9.20 -- distinct type. The consent text version sent with a publication request differs from [network.lapis.cloud.shared.domain.MemberPublicBioRules.CONSENT_TEXT_VERSION]. */
@RpcServiceException
class MemberPublicBioConsentOutdatedException(
    override val message: String = "The consent text has changed -- please confirm again",
) : AbstractServiceException()

/** Welle V1.9.20 -- distinct type. The text is too long, has too many line breaks or carries control characters. */
@RpcServiceException
class MemberPublicBioValidationException(
    override val message: String = "The short introduction is not valid",
) : AbstractServiceException()

/** Welle V1.9.20 -- distinct type. The caller is neither eligible (board mandate / politician) nor holds a stored short introduction, or is not an ACTIVE member when publishing. */
@RpcServiceException
class MemberPublicBioNotEligibleException(
    override val message: String = "Not eligible for a public short introduction",
) : AbstractServiceException()

/** Welle V1.9.20 -- distinct type, thrown when a public-profile action exceeds its per-member rate limit. */
@RpcServiceException
class MemberPublicBioRateLimitedException(
    override val message: String = "Too many public profile actions",
) : AbstractServiceException()

/**
 * Welle V1.9.56 "E-Mail-Änderung absichern" -- distinct types (Kilua RPC transmits only the subclass discriminator, see
 * [MemberEmailInUseException]). Proposals by a third party (board/admin), the emergency path and the old-address
 * notice need a working outbound mail transport: without the warning mail to the OLD address no third-party path is
 * safe. Thrown instead of silently skipping the mail.
 */
@RpcServiceException
class EmailChangeMailUnavailableException(
    override val message: String = "Outbound mail is not configured -- an address change by another person is not possible",
) : AbstractServiceException()

/** Welle V1.9.56 -- distinct type. The new address and its repetition differ. */
@RpcServiceException
class EmailChangeRepeatMismatchException(
    override val message: String = "The two new e-mail addresses are not identical",
) : AbstractServiceException()

/**
 * Welle V1.9.56 -- distinct type. The requested path is structurally impossible for this target or caller: the
 * target is the caller itself (proposal / emergency path), a GUEST, DECEASED or anonymized, the e-mail changes
 * through the identity provider (Keycloak, non-ADMIN), or `MemberService.updateMemberCoreData` was asked to change
 * the address directly. A pure role violation stays a [ForbiddenException].
 */
@RpcServiceException
class EmailChangeNotAllowedException(
    override val message: String = "This e-mail change is not allowed for this member",
) : AbstractServiceException()

/** Welle V1.9.56 -- distinct type. The new address equals the current one. */
@RpcServiceException
class EmailChangeAlreadyCurrentException(
    override val message: String = "The new e-mail address equals the current one",
) : AbstractServiceException()

/** Welle V1.9.56 -- distinct type. No open change with this id exists for this caller (never says "missing" vs. "foreign"). */
@RpcServiceException
class EmailChangePendingNotFoundException(
    override val message: String = "No such pending e-mail change",
) : AbstractServiceException()

/**
 * Welle V1.9.56 -- distinct type (the generic [RateLimitedException] maps to a client toast about the article preview). Thrown
 * by the address-change service when a proposal budget (per target / per initiator) or the wrong-password budget of a member
 * is exhausted.
 */
@RpcServiceException
class EmailChangeRateLimitedException(
    override val message: String = "Too many e-mail change attempts -- try again later",
) : AbstractServiceException()

/**
 * Welle V1.9.57 "Admin-Peer-Schutz" -- distinct type. The peer protection refuses the action against this target (an
 * ADMIN account, or protected data of one). Kilua RPC transmits only the subclass: the client shows a fixed text and
 * takes the precise reason from `IPrivilegedActionService.getPeerActionDecisions`.
 */
@RpcServiceException
class PeerProtectionDeniedException(
    override val message: String = "This action against this account is not permitted",
) : AbstractServiceException()

/**
 * Welle V1.9.57 -- distinct type. The action against an ADMIN account is never executed directly: it needs the approval
 * of a second administrator (`IPrivilegedActionService.request...`). A stale dialog gets this instead of a silent change.
 */
@RpcServiceException
class PeerApprovalRequiredException(
    override val message: String = "This action needs the approval of a second administrator",
) : AbstractServiceException()

/** Welle V1.9.57 -- distinct type. The action needs a second administrator, but none is eligible (tenure, status, availability). */
@RpcServiceException
class NoSecondAdminException(
    override val message: String = "No second administrator is eligible to approve this action",
) : AbstractServiceException()

/** Welle V1.9.57 -- distinct type. The request is not (or no longer) in the state this call needs, or an equal one is already open. */
@RpcServiceException
class PrivilegedActionStateException(
    override val message: String = "The request is not in a state that allows this action",
) : AbstractServiceException()

/**
 * V1.9.101 -- the committee-candidate search was called too often. Kilua RPC transports only the
 * exception type (not the message) and has no real HTTP 429, so the "429" of the spec is this type.
 */
@RpcServiceException
class SearchRateLimitedException(
    override val message: String = "Too many search requests",
) : AbstractServiceException()

/**
 * V1.9.107 -- `IConferenceRecordingService.retryRecordingComposition` refused: the recording is not in a repairable state
 * (not FAILED, not COMPOSE_FAILED, or another caller already restarted it). Typed instead of [ConflictException] because
 * a conflict's message does not reliably reach the client, see `docs/architecture/typed-conflict-errors.adoc`.
 */
@RpcServiceException
class RecordingRetryNotAllowedException(
    override val message: String = "This recording cannot be re-processed",
) : AbstractServiceException()

/** V1.9.107 -- the raw per-track files of a FAILED recording are no longer (completely) on disk, so a retry cannot work. */
@RpcServiceException
class RecordingRawFilesMissingException(
    override val message: String = "The raw recordings are no longer available",
) : AbstractServiceException()

/** V1.9.107 -- a manual composition retry was refused by one of the rate limits (spacing, per-24h cap, per-member call rate). */
@RpcServiceException
class RecordingRetryRateLimitedException(
    override val message: String = "Too many composition retries, try again later",
) : AbstractServiceException()

/** V1.9.109 -- `IConferenceRecordingService.recomputeRecording` refused: the recording is neither READY nor a repairable FAILED one. */
@RpcServiceException
class RecordingRecomputeNotAllowedException(
    override val message: String = "This recording cannot be recomputed",
) : AbstractServiceException()

/** V1.9.109 -- a recompute was refused by a rate limit (per-member call rate, or the per-recording budget shared with the composition retry). */
@RpcServiceException
class RecordingRecomputeRateLimitedException(
    override val message: String = "Too many recomputations, try again later",
) : AbstractServiceException()

/** V1.9.109 -- a recompute of this recording is already queued or running (or another caller started it first). */
@RpcServiceException
class RecordingRecomputeInProgressException(
    override val message: String = "This recording is already being recomputed",
) : AbstractServiceException()

/** V1.9.109 -- not enough free disk space for the work files and the new copy; nothing was started. */
@RpcServiceException
class RecordingRecomputeInsufficientDiskException(
    override val message: String = "Not enough free disk space to recompute this recording",
) : AbstractServiceException()

/**
 * V1.9.134 -- distinct type (Kilua RPC transmits only the subclass discriminator). The agreement/terms version or hash sent with a
 * registration (`registerApplication`, `registerFriend`, `applyForMembership`) is no longer the current text: the client reloads the text
 * and asks the person to read it again.
 */
@RpcServiceException
class AgreementTextOutdatedException(
    override val message: String = "The agreement text has changed -- please read it again",
) : AbstractServiceException()

/** V1.9.134 -- distinct type. Empty or over-long text, unusable characters, bad label format, `validFrom` out of range, or a text equal to the built-in placeholder. */
@RpcServiceException
class AgreementTextInvalidException(
    override val message: String = "The agreement text is not valid",
) : AbstractServiceException()

/** V1.9.148 -- distinct type. An encounter entry notice (ENC kinds) breaks the paragraph rule (at least four paragraphs, length limits) or its label is too long. */
@RpcServiceException
class AgreementTextLayoutInvalidException(
    override val message: String = "The entry notice does not follow the required layout",
) : AbstractServiceException()

/** V1.9.134 -- distinct type. The version label is already used by a published version or by the built-in placeholder of that kind. */
@RpcServiceException
class AgreementTextVersionLabelTakenException(
    override val message: String = "This version label is already in use",
) : AbstractServiceException()

/** V1.9.134 -- distinct type. At publication the draft is missing or differs from the one the admin previewed. */
@RpcServiceException
class AgreementTextDraftChangedException(
    override val message: String = "The draft has changed -- please review it again",
) : AbstractServiceException()

/** V1.9.143 -- distinct type. The admin acknowledged an older version of the operator notice (or none) when switching the pulpit recording on. */
@RpcServiceException
class PulpitRecordingNoticeOutdatedException(
    override val message: String = "The operator notice has changed -- please read it again",
) : AbstractServiceException()

/** V1.9.143 -- distinct type. A recording start waits for the confirmation of the person at the pulpit (who has been asked). */
@RpcServiceException
class PulpitRecordingAwaitingConfirmationException(
    override val message: String = "Waiting for the confirmation of the pulpit",
) : AbstractServiceException()

/** V1.9.143 -- distinct type. The server-wide limit of simultaneous pulpit recordings is reached. */
@RpcServiceException
class PulpitRecordingLimitReachedException(
    override val message: String = "The maximum number of simultaneous recordings is reached",
) : AbstractServiceException()

/** V1.9.143 -- distinct type. This server has no recording service configured, or its disk budget is exhausted. */
@RpcServiceException
class PulpitRecordingUnavailableException(
    override val message: String = "The recording service is not available",
) : AbstractServiceException()

/** V1.9.143 -- distinct type. A person of the congregation currently holds the floor; recording is paused for the duration (echo risk). */
@RpcServiceException
class PulpitRecordingFloorActiveException(
    override val message: String = "No recording while a person of the congregation speaks",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The admin acknowledged an older version of the operator notice (or none) when switching the member finder on. */
@RpcServiceException
class MemberFinderNoticeOutdatedException(
    override val message: String = "The operator notice has changed -- please read it again",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The member finder is switched off for this instance. Reveals nothing about any member. */
@RpcServiceException
class MemberFinderUnavailableException(
    override val message: String = "The member finder is not available",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The consent text changed since the member read it; the member is asked to read it again. Concerns the caller only. */
@RpcServiceException
class MemberFinderConsentOutdatedException(
    override val message: String = "The consent text has changed -- please read it again",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The member did not confirm being of age. Concerns the caller only. */
@RpcServiceException
class MemberFinderAdultConfirmationRequiredException(
    override val message: String = "Please confirm that you are of age",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The caller has no derivable region, or is known to be a minor. Concerns the caller's own data only. */
@RpcServiceException
class MemberFinderNotEligibleException(
    override val message: String = "The member finder is not available for this account",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The caller has no effective consent. */
@RpcServiceException
class MemberFinderConsentRequiredException(
    override val message: String = "Please consent to the member finder first",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. A consent was granted less than 24 hours ago (applies to granting again, never to revoking). */
@RpcServiceException
class MemberFinderRegrantCooldownException(
    override val message: String = "Please wait before consenting again",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The caller's own region has no visible group size yet. The caller sees this about their own region anyway. */
@RpcServiceException
class MemberFinderRegionNotVisibleException(
    override val message: String = "There is no visible group in your region yet",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The caller already has the maximum number of pending requests. Phantom and declined requests count like open ones. */
@RpcServiceException
class MemberFinderLimitReachedException(
    override val message: String = "The maximum number of pending requests is reached",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The note is longer than 200 characters. */
@RpcServiceException
class MemberFinderNoteInvalidException(
    override val message: String = "The note is too long",
) : AbstractServiceException()

/** V1.9.144 -- distinct type. The caller exceeded the rate limit; concerns the caller's own behaviour only. */
@RpcServiceException
class MemberFinderRateLimitedException(
    override val message: String = "Too many actions in a short time. Please try again later.",
) : AbstractServiceException()

/** V1.9.156 -- distinct type. The event allows recording / streaming and the participant has not acknowledged the capture consent. */
@RpcServiceException
class EventCaptureNoticeRequiredException(
    override val message: String = "Please confirm the recording notice of this event",
) : AbstractServiceException()

/** V1.9.156 -- distinct type. The acknowledged capture consent is not the current text (a new version was published meanwhile). */
@RpcServiceException
class EventCaptureNoticeOutdatedException(
    override val message: String = "The recording notice has changed -- please read it again",
) : AbstractServiceException()

/** V1.9.156 -- distinct type. The release of this event, or the instance switch, cannot be changed right now. */
@RpcServiceException
class EventCaptureChangeLockedException(
    override val message: String = "The recording release cannot be changed while the event room is active",
) : AbstractServiceException()

/** V1.9.280 -- distinct type. The release cannot be switched off while a recording or a stream of the event room is running. */
@RpcServiceException
class EventCaptureStillCapturingException(
    override val message: String = "The recording release cannot be switched off while a recording or stream is running",
) : AbstractServiceException()

/**
 * V1.9.280 -- distinct type, only for moderators. Somebody in the event room has not acknowledged the current capture consent, so a recording / stream
 * is not started. Carries neither a name nor a number.
 */
@RpcServiceException
class EventRoomCaptureConsentMissingException(
    override val message: String = "Not everybody in the room has agreed to the recording yet",
) : AbstractServiceException()

/** V1.9.156 -- distinct type. The admin acknowledged an older version of the operator notice (or none) when switching event capture on. */
@RpcServiceException
class EventCaptureOperatorNoticeOutdatedException(
    override val message: String = "The operator notice has changed -- please read it again",
) : AbstractServiceException()

/** V1.9.156 -- distinct type. Event capture cannot be switched off while an event room is being recorded or streamed. */
@RpcServiceException
class EventCaptureBusyException(
    override val message: String = "A recording or stream is running in an event room",
) : AbstractServiceException()

/** V1.9.156 -- distinct type. No consent text for event capture was published yet. */
@RpcServiceException
class EventCaptureTextMissingException(
    override val message: String = "Publish the recording consent text for events first",
) : AbstractServiceException()

/** V1.9.158 -- distinct type. A recording of an event room is for the board or the administration only. */
@RpcServiceException
class EventRoomRecordingAccessLevelNotAllowedException(
    override val message: String = "A recording of an event room is for the board or the administration only",
) : AbstractServiceException()

/** V1.9.158 -- distinct type, sent only to moderators. Recording and streaming are not enabled for events on this instance. */
@RpcServiceException
class EventRoomCaptureBlockedByAdminException(
    override val message: String = "Recording and streaming are not enabled for events on this instance",
) : AbstractServiceException()

/** V1.9.158 -- distinct type, sent only to moderators. The organizers did not release recording and streaming for this event. */
@RpcServiceException
class EventRoomCaptureBlockedByOrganizerException(
    override val message: String = "The organizers did not release recording and streaming for this event",
) : AbstractServiceException()

/** V1.9.158 -- distinct type. A recording is already running in this room. */
@RpcServiceException
class ConferenceRecordingAlreadyActiveException(
    override val message: String = "A recording is already running",
) : AbstractServiceException()

/** V1.9.158 -- distinct type. The conference has already ended. */
@RpcServiceException
class ConferenceRoomEndedException(
    override val message: String = "This conference has already ended",
) : AbstractServiceException()

/** V1.9.222 -- distinct type. The gallery can no longer be changed (auction with bids or closed, crowdfunding project decided). */
@RpcServiceException
class GalleryLockedException(
    override val message: String = "The gallery can no longer be changed",
) : AbstractServiceException()

/** V1.9.222 -- distinct type. The id list of a re-order is not exactly the set of all pictures of the owner. */
@RpcServiceException
class GalleryOrderMismatchException(
    override val message: String = "The order does not match the pictures of the gallery",
) : AbstractServiceException()

/** V1.9.225 -- distinct type. The organisation is not a political party; the party report is not available. */
@RpcServiceException
class PartyReportNotEnabledException(
    override val message: String = "The party report is only available to political parties",
) : AbstractServiceException()

/** V1.9.225 -- distinct type. The sheet was changed by somebody else since it was loaded. */
@RpcServiceException
class PartyReportRevisionConflictException(
    override val message: String = "The report sheet was changed in the meantime",
) : AbstractServiceException()

/** V1.9.225 -- distinct type. Year, unit, position or amount of a party-report call is not valid. */
@RpcServiceException
class PartyReportInvalidInputException(
    override val message: String = "Invalid input for the party report",
) : AbstractServiceException()

/**
 * V1.9.289 (R4a) -- distinct type. Changing the bookkeeping mode of a unit that already has bookings needs the caller to confirm the
 * CURRENT number of bookings (the number they saw is stale or missing).
 */
@RpcServiceException
class PartyReportModeConfirmationRequiredException(
    override val message: String = "The number of bookings changed or was not confirmed",
) : AbstractServiceException()

/** V1.9.289 (R4a) -- distinct type. The proposal from the bookings is out of date (the bookings or the mapping changed). */
@RpcServiceException
class PartyReportProposalStaleException(
    override val message: String = "The proposal from the bookings is out of date",
) : AbstractServiceException()

/** V1.9.289 (R4a) -- distinct type. No proposal exists for this unit: mode C, or a sub-unit. */
@RpcServiceException
class PartyReportProposalNotAvailableException(
    override val message: String = "No proposal from the bookings exists for this unit",
) : AbstractServiceException()

/** V1.9.291 (R6) -- distinct type. Nothing changed since the newest kept version of this year and scope; there is nothing new to keep. */
@RpcServiceException
class PartyReportVersionUnchangedException(
    override val message: String = "Nothing changed since the newest kept version",
) : AbstractServiceException()

/** V1.9.291 (R6) -- distinct type. The version is not in the state the step needs (already declared, already final, wrong scope, wrong checksum). */
@RpcServiceException
class PartyReportVersionStateException(
    override val message: String = "The version is not in the right state for this step",
) : AbstractServiceException()

/** V1.9.291 (R6) -- distinct type. The report content is larger than the size budget of a kept version. */
@RpcServiceException
class PartyReportVersionTooLargeException(
    override val message: String = "The report is too large to be kept as a version",
) : AbstractServiceException()

/** V1.9.291 (R6) -- distinct type. The stored content of a kept version does not match its checksum or has an unknown format. */
@RpcServiceException
class PartyReportVersionIntegrityException(
    override val message: String = "The stored version does not match its checksum",
) : AbstractServiceException()

/** V1.9.291 (R6) -- distinct type. The set of versions to delete changed since the preview; look at the preview again. */
@RpcServiceException
class PartyReportVersionDeletionStaleException(
    override val message: String = "The versions to delete changed since the preview",
) : AbstractServiceException()

/** V1.9.289 (R4a) -- distinct type. A chapter treasurer must not book donations (the party donation rules are organisation-wide). */
@RpcServiceException
class ChapterDonationFederalOnlyException(
    override val message: String = "Donations can only be booked on the federal level",
) : AbstractServiceException()

/** V1.9.225 -- distinct type. A regional chapter with party-report values (or an empty sheet) cannot be deleted. */
@RpcServiceException
class RegionalChapterHasPartyReportValuesException(
    override val message: String = "Regional chapter has party report values",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. LupaBB rejected the stored or given credentials (user, password or API key). */
@RpcServiceException
class LupaBbAuthRejectedException(
    override val message: String = "LupaBB rejected the credentials",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. LupaBB could not be reached or answered with a server error or a timeout. */
@RpcServiceException
class LupaBbUnavailableException(
    override val message: String = "LupaBB is not reachable",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. LupaBB answered with something this version does not understand. */
@RpcServiceException
class LupaBbUnexpectedResponseException(
    override val message: String = "LupaBB sent an unexpected response",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. The LupaBB data set exceeds a size limit of the sync. */
@RpcServiceException
class LupaBbLimitExceededException(
    override val message: String = "The LupaBB data set exceeds the limits of the sync",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. A sync is running already. */
@RpcServiceException
class LupaBbSyncBusyException(
    override val message: String = "A LupaBB sync is already running",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. LupaBB was queried less than a minute ago. */
@RpcServiceException
class LupaBbSyncRateLimitedException(
    override val message: String = "LupaBB was queried a moment ago; try again in a minute",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. The preview is unknown, expired, used or belongs to somebody else. */
@RpcServiceException
class LupaBbPreviewExpiredException(
    override val message: String = "The preview is no longer valid",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. The member is linked to another LupaBB person already (Kilua transfers the type, not the message). */
@RpcServiceException
class LupaBbMemberAlreadyLinkedException(
    override val message: String = "The member is linked to another LupaBB person",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. No credentials are stored. */
@RpcServiceException
class LupaBbCredentialsMissingException(
    override val message: String = "No LupaBB credentials are stored",
) : AbstractServiceException()

/** V1.9.226 -- distinct type. The server has no encryption key, so credentials cannot be stored. */
@RpcServiceException
class LupaBbEncryptionKeyMissingException(
    override val message: String = "The server has no secret encryption key",
) : AbstractServiceException()

// ---- V1.9.227 "Sitzung in der Videokonferenz": Kilua RPC transports only the exception TYPE, so each refusal has its own type. ----

/** The Sitzung already has a linked Veranstaltung. */
@RpcServiceException
class MeetingAlreadyLinkedException(
    override val message: String = "Meeting already linked to an event",
) : AbstractServiceException()

/** The Veranstaltung is already linked to a Sitzung. */
@RpcServiceException
class EventAlreadyLinkedException(
    override val message: String = "Event already linked to a meeting",
) : AbstractServiceException()

/** The Sitzung cannot be announced / aligned: it is cancelled, held or in the past. */
@RpcServiceException
class MeetingNotAnnounceableException(
    override val message: String = "Meeting cannot be announced",
) : AbstractServiceException()

/** The Sitzung is an in-person meeting without a location (or an online one on a server without video conferences). */
@RpcServiceException
class MeetingLocationMissingException(
    override val message: String = "Meeting has no location",
) : AbstractServiceException()

/** The link is not the one the caller saw (dissolved or replaced meanwhile). */
@RpcServiceException
class MeetingEventLinkStaleException(
    override val message: String = "Link changed meanwhile",
) : AbstractServiceException()

/** The Veranstaltung cannot be linked: cancelled, or an instance of a running series. */
@RpcServiceException
class EventNotLinkableException(
    override val message: String = "Event cannot be linked",
) : AbstractServiceException()

// ---- V1.9.229: an officer of a Sitzung manages that Sitzung's event, within limits. Each refusal has its own type (Kilua RPC transports the type). ----

/** An officer tried to make an event public or to touch an already public one -- that stays with the board. */
@RpcServiceException
class MeetingEventVisibilityReservedException(
    override val message: String = "Only the board may make an event public or change a public one",
) : AbstractServiceException()

/** An officer tried to change a field reserved to the board (fee, capacity, room, public URL, ...). */
@RpcServiceException
class MeetingEventFieldReservedException(
    override val message: String = "This field is changed by the board",
) : AbstractServiceException()

/** An officer tried to cancel an event with a fee. */
@RpcServiceException
class MeetingEventCancelReservedException(
    override val message: String = "Only the board cancels a paid event",
) : AbstractServiceException()

// ---- V1.9.234: deleting a mailing list. Each refusal has its own type (Kilua RPC transports the type, not the text). ----

/** A DYNAMIC (automatic / mandatory) list can never be deleted -- enforced on the server. */
@RpcServiceException
class MailingListNotDeletableException(
    override val message: String = "Automatic mailing lists cannot be deleted",
) : AbstractServiceException()

/** The list has a message in QUEUED state (being sent); deleting must wait until the send is finished. */
@RpcServiceException
class MailingListSendingInProgressException(
    override val message: String = "The mailing list is being sent",
) : AbstractServiceException()

// ---- V1.9.237: "Neue Nachricht". Fixed texts, never an id or a name (no existence oracle). Kilua RPC transports the type, not the text. ----

/** The recipient cannot be written to: unknown, malformed, not an organization member, anonymized or blocked -- ALL answered identically. */
@RpcServiceException
class DirectMessageRecipientUnavailableException(
    override val message: String = "This recipient is not available",
) : AbstractServiceException()

/** The group is unknown, inactive, not addressable or not one of the caller's groups -- ALL answered identically. */
@RpcServiceException
class DirectMessageGroupUnavailableException(
    override val message: String = "This group is not available",
) : AbstractServiceException()

/** The group has more recipients than one send may reach ([network.lapis.cloud.shared.domain.DirectMessageRules.MAX_RECIPIENTS_PER_SEND]). */
@RpcServiceException
class DirectMessageGroupTooLargeException(
    override val message: String = "This group is too large for one message",
) : AbstractServiceException()

/** Too many messages or searches in a short time. */
@RpcServiceException
class DirectMessageRateLimitedException(
    override val message: String = "Too many messages in a short time",
) : AbstractServiceException()

// ---- V1.9.246: "Aktionen A1". Fixed texts, never an id, a name or a title. Kilua RPC transports the type, not the text. ----

/** A permanent limit of the activism module was reached (contributions per day, reports per day, a second open report, list lengths). */
@RpcServiceException
class ActivismLimitReachedException(
    override val message: String = "A limit of the action module was reached",
) : AbstractServiceException()

/** The call needs the action to be running (contribution, signal) or completed (result) and it is not. */
@RpcServiceException
class ActivismNotRunningException(
    override val message: String = "The action is not in the required state",
) : AbstractServiceException()

/** An idea cannot be approved by the person who created it. */
@RpcServiceException
class ActivismSelfApprovalException(
    override val message: String = "An action cannot be approved by its creator",
) : AbstractServiceException()

/** The action was changed meanwhile ([network.lapis.cloud.shared.domain.ActivismActionDetailDto.revision] no longer matches). */
@RpcServiceException
class ActivismRevisionConflictException(
    override val message: String = "The action was changed meanwhile",
) : AbstractServiceException()

/** The caller already has an open report for this action. */
@RpcServiceException
class ActivismReportOpenException(
    override val message: String = "There is already an open report",
) : AbstractServiceException()

/** An action has 1 to 10 responsible persons. */
@RpcServiceException
class ActivismResponsibleLimitException(
    override val message: String = "An action needs 1 to 10 responsible persons",
) : AbstractServiceException()

/** The requested status change is not allowed from the current status (or not for the caller's role). */
@RpcServiceException
class ActivismInvalidTransitionException(
    override val message: String = "This status change is not allowed",
) : AbstractServiceException()

/** V1.9.254 -- distinct type. Pause mode: neither a recording nor a live stream is running in this room, so there is nothing to pause. */
@RpcServiceException
class ConferenceRoomPauseNothingToPauseException(
    override val message: String = "Neither a recording nor a live stream is running",
) : AbstractServiceException()

/** V1.9.254 -- distinct type. The room is paused: a recording or stream cannot be started (or a paused stream resumed on its own) until the room is resumed. */
@RpcServiceException
class ConferenceRoomPausedException(
    override val message: String = "The session is paused",
) : AbstractServiceException()

/** V1.9.254 -- distinct type. The recording already has the maximum number of pauses. */
@RpcServiceException
class ConferenceRoomPauseLimitException(
    override val message: String = "Too many pauses in this recording",
) : AbstractServiceException()

/** V1.9.274 -- distinct type. The stream key of this broadcast is missing for a per-broadcast destination. Fixed text, never contains the input. */
@RpcServiceException
class ConferenceStreamBroadcastKeyMissingException(
    val destinationId: String = "",
    override val message: String = "The stream key of this broadcast is missing",
) : AbstractServiceException()

/** V1.9.274 -- distinct type. A persistent destination holds no stored key (e.g. after a backup restore); the ADMIN has to enter it again. */
@RpcServiceException
class ConferenceStreamStoredKeyMissingException(
    val destinationId: String = "",
    override val message: String = "The stream destination holds no stored key",
) : AbstractServiceException()

/** V1.9.274 -- distinct type. The viewer page address was not accepted. Fixed text, never echoes the input. */
@RpcServiceException
class ConferenceStreamViewerUrlRejectedException(
    val destinationId: String = "",
    override val message: String = "The address was not accepted",
) : AbstractServiceException()

/** V1.9.274 -- distinct type. The stream key has invalid characters or is too long. Fixed text, never echoes the input. */
@RpcServiceException
class ConferenceStreamBroadcastKeyRejectedException(
    override val message: String = "The key contains invalid characters or is too long",
) : AbstractServiceException()

/** V1.9.275 -- distinct type. A target can only be reconnected while the stream is live. Fixed text. */
@RpcServiceException
class ConferenceStreamReconnectNotLiveException(
    override val message: String = "Reconnecting is only possible during a running broadcast",
) : AbstractServiceException()

/** V1.9.275 -- distinct type. Only a failed target can be reconnected. Fixed text. */
@RpcServiceException
class ConferenceStreamTargetNotFailedException(
    override val message: String = "This target has not failed",
) : AbstractServiceException()

/** V1.9.275 -- distinct type. A destination with a persistent key takes no new key when reconnecting. Fixed text, never echoes the input. */
@RpcServiceException
class ConferenceStreamTargetKeyPersistentException(
    override val message: String = "This target uses a persistent key; it is changed under the streaming destinations",
) : AbstractServiceException()

/** V1.9.275 -- distinct type. LiveKit refused to add the target's output again. Fixed text. */
@RpcServiceException
class ConferenceStreamReconnectFailedException(
    override val message: String = "The target could not be reconnected",
) : AbstractServiceException()

/** Welle V1.9.305 -- distinct type. Publication requested but the board has not marked the caller as a founding member. */
@RpcServiceException
class FoundingMemberNotSetException(
    override val message: String = "Not marked as a founding member",
) : AbstractServiceException()

/** Welle V1.9.305 -- distinct type. The caller's status does not allow publishing the founding-member label. */
@RpcServiceException
class FoundingMemberNotEligibleException(
    override val message: String = "Member status does not allow publishing the founding-member label",
) : AbstractServiceException()

/** Welle V1.9.305 -- distinct type. The consent text version sent differs from the current one. */
@RpcServiceException
class FoundingMemberConsentOutdatedException(
    override val message: String = "The consent text has changed -- please confirm again",
) : AbstractServiceException()

/** Welle V1.9.305 -- distinct type. Too many founding-member visibility changes. */
@RpcServiceException
class FoundingMemberRateLimitedException(
    override val message: String = "Too many founding-member actions",
) : AbstractServiceException()

/** Welle V1.9.307 -- distinct type. The external member id is already assigned to another member of the same source (no id value in the message). */
@RpcServiceException
class ExternalMemberIdTakenException(
    override val message: String = "The external member id is already assigned to another member",
) : AbstractServiceException()

/** Welle V1.9.307 -- distinct type. No external-id source is configured on this instance (`LAPIS_KEYCLOAK_EXTERNAL_ID_SOURCE`). */
@RpcServiceException
class ExternalMemberIdSourceNotConfiguredException(
    override val message: String = "No external member id source is configured",
) : AbstractServiceException()

/**
 * Welle V1.9.315 -- distinct type (Kilua RPC transmits only the exception TYPE). The online membership application is switched off on this
 * instance. Constant message: no reason, no Keycloak hint, independent of the input.
 */
@RpcServiceException
class MembershipApplicationClosedException(
    override val message: String = MEMBERSHIP_APPLICATION_CLOSED_MESSAGE,
) : AbstractServiceException()

const val MEMBERSHIP_APPLICATION_CLOSED_MESSAGE = "Online membership applications are not available on this server."

/**
 * Welle V1.9.340 -- distinct type (Kilua RPC transmits only the exception TYPE, so the client cannot read a message). An article text is
 * nested deeper than the allowed limit (quotes, lists, emphasis); refused when saving, submitting, previewing or importing. Constant message,
 * independent of the input; the client shows its own translated text.
 */
@RpcServiceException
class ArticleTextTooDeeplyNestedException(
    override val message: String = ARTICLE_TEXT_TOO_DEEPLY_NESTED_MESSAGE,
) : AbstractServiceException()

const val ARTICLE_TEXT_TOO_DEEPLY_NESTED_MESSAGE =
    "Der Text ist zu tief verschachtelt (höchstens 64 Ebenen aus Zitaten, Listen und Hervorhebungen). Bitte vereinfachen Sie die Gliederung."

// ── Welle V1.9.320 "Auktionen in Euro mit Direktzahlung" -- distinct types (Kilua RPC transmits only the exception TYPE). Every message is a
// CONSTANT: it never contains an amount, an IBAN, a link, a holder name or an id.

/** The requested auction currency is not one of `AuctionCurrencies.SUPPORTED` (or an LTR call got a Fiat code). */
@RpcServiceException
class AuctionCurrencyUnsupportedException(
    override val message: String = "This auction currency is not supported",
) : AbstractServiceException()

/** Auctions in Euro are switched off on this instance (new Fiat listings are refused; running ones stay settleable). */
@RpcServiceException
class AuctionFiatDisabledException(
    override val message: String = "Auctions in Euro are not enabled on this server",
) : AbstractServiceException()

/** The seller has not acknowledged the CURRENT seller disclaimer (or echoed a stale version/hash). */
@RpcServiceException
class AuctionFiatDisclaimerRequiredException(
    override val message: String = "The current seller notice for auctions in Euro must be acknowledged first",
) : AbstractServiceException()

/** The currency/prices of an auction cannot be changed any more because a bid exists. */
@RpcServiceException
class AuctionCurrencyLockedException(
    override val message: String = "The currency cannot be changed after the first bid",
) : AbstractServiceException()

/** An LTR operation was called on a Fiat auction, or the other way round. */
@RpcServiceException
class AuctionCurrencyMismatchException(
    override val message: String = "This operation does not match the currency of the auction",
) : AbstractServiceException()

/** Which input of the seller's payment details was rejected -- never the value itself. */
@kotlinx.serialization.Serializable
enum class AuctionPaymentDetailsField { ACCOUNT_HOLDER, IBAN, PAYMENT_LINK, MISSING }

/** The seller's payment details were rejected; [field] names the input, the message is constant. */
@RpcServiceException
class AuctionPaymentDetailsInvalidException(
    val field: AuctionPaymentDetailsField = AuctionPaymentDetailsField.MISSING,
    override val message: String = "The payment details are invalid",
) : AbstractServiceException()

/** The payment or goods confirmation was already given (or the auction is already COMPLETED). */
@RpcServiceException
class AuctionAlreadyConfirmedException(
    override val message: String = "This confirmation was already given",
) : AbstractServiceException()

/** An amount is outside of `AuctionCurrencies.MIN_MINOR`..`MAX_MINOR`. */
@RpcServiceException
class AuctionAmountOutOfRangeException(
    override val message: String = "The amount is outside of the allowed range",
) : AbstractServiceException()

/** `LAPIS_SECRET_ENCRYPTION_KEY` is not configured, so payment details cannot be stored sealed: no Fiat auction can be created. */
@RpcServiceException
class AuctionFiatEncryptionUnavailableException(
    override val message: String = "Auctions in Euro are unavailable: the server has no encryption key configured",
) : AbstractServiceException()

// ── Welle V1.9.321 "Preisvorschlag" -- distinct types, constant messages (never an amount, an id or a name). ──

/** A price offer is not possible here: LTR, offers not enabled, no Sofortkauf price, auction not open, the seller himself, or the wrong role. */
@RpcServiceException
class AuctionOfferNotAllowedException(
    override val message: String = "A price offer is not possible for this auction",
) : AbstractServiceException()

/** The offered amount is outside the allowed range of this auction. */
@RpcServiceException
class AuctionOfferAmountInvalidException(
    override val message: String = "The offered amount is outside the allowed range",
) : AbstractServiceException()

/** The buyer already has an open negotiation (his proposal, or a counter-offer addressed to him) on this auction. */
@RpcServiceException
class AuctionOfferBuyerHasOpenException(
    override val message: String = "You already have an open price offer for this auction",
) : AbstractServiceException()

/** The auction already holds the most open proposals it takes ([network.lapis.cloud.shared.domain.AuctionOfferRules.MAX_OPEN_OFFERS_PER_AUCTION]). */
@RpcServiceException
class AuctionOfferAuctionFullException(
    override val message: String = "This auction has reached its limit of open price offers",
    val openCount: Int = 0,
) : AbstractServiceException()

/** The auction reached the hard cap of offer rows; no further price offer is possible for this auction. */
@RpcServiceException
class AuctionOfferLimitReachedException(
    override val message: String = "No further price offer is possible for this auction",
) : AbstractServiceException()

/**
 * The buyer cannot make further price offers on this auction: either three of his proposals were declined and the block runs until
 * [blockedUntil] (ISO date-time, UTC), or (empty [blockedUntil]) he used up the number of proposals one buyer may make on one auction.
 * Only the blocked buyer himself receives [blockedUntil].
 */
@RpcServiceException
class AuctionOfferBlockedException(
    override val message: String = "You cannot make further price offers on this auction",
    val blockedUntil: String = "",
) : AbstractServiceException()

/** The notice text echoed with the offer is not the current one (unknown version or language, or a wrong hash). Fetch the notice again. */
@RpcServiceException
class AuctionOfferNoticeMismatchException(
    override val message: String = "The notice shown does not match the current version; please reload it",
) : AbstractServiceException()

/**
 * The offer was answered (or ended) before the caller acted. [answer] is the effective status it has now: ACCEPTED, DECLINED, COUNTERED, EXPIRED,
 * or WITHDRAWN (a second withdrawal). Only the author of the offer ever receives it.
 */
@RpcServiceException
class AuctionOfferAlreadyAnsweredException(
    override val message: String = "This offer has already been answered",
    val answer: AuctionOfferStatus = AuctionOfferStatus.EXPIRED,
) : AbstractServiceException()

/** The current price of the auction has overtaken the offered amount. */
@RpcServiceException
class AuctionOfferOutbidException(
    override val message: String = "The offer was overtaken by the current price",
) : AbstractServiceException()

/** The offer is not open any more (decided, withdrawn, expired, or the auction ended). Also the answer to a double acceptance. */
@RpcServiceException
class AuctionOfferNotOpenException(
    override val message: String = "This offer is not open any more",
) : AbstractServiceException()

/** Price offers are fixed at creation: the terms of this auction can no longer be changed. */
@RpcServiceException
class AuctionOffersImmutableException(
    override val message: String = "The terms of this auction cannot be changed because of its price offers",
) : AbstractServiceException()

// ---- V1.9.322 (Fiat wave c, step c2): visibility of auctions to partner servers. Constant messages: never an id, an amount or a title. ----

/** The auction ends in less than two hours: it cannot be shared (a hint that would be withdrawn almost at once is noise). */
@RpcServiceException
class AuctionFederationEndsTooSoonException(
    override val message: String = "This auction ends too soon to be shared with partner servers",
) : AbstractServiceException()

/** The seller already shares the maximum number of auctions. */
@RpcServiceException
class AuctionFederationShareLimitException(
    override val message: String = "The maximum number of shared auctions is reached",
) : AbstractServiceException()

/** The exchange is switched off, no signing key is available or the auction module is off. */
@RpcServiceException
class AuctionFederationUnavailableException(
    override val message: String = "Sharing auctions with partner servers is not available",
) : AbstractServiceException()

/** The title of the auction cannot be shown to partners (empty, link, control characters). */
@RpcServiceException
class AuctionFederationTitleException(
    override val message: String = "The title of this auction cannot be shown to partner servers",
) : AbstractServiceException()

/** This auction cannot be shared (not a Euro auction, not open, or the caller may not share it). */
@RpcServiceException
class AuctionFederationNotAllowedException(
    override val message: String = "This auction cannot be shared with partner servers",
) : AbstractServiceException()

// ---- V1.9.379: push notifications. Fixed texts, never an endpoint, a host or a token. ----

/** The push registration was refused (endpoint or keys not acceptable) -- every reason answered identically. */
@RpcServiceException
class PushDeviceRejectedException(
    override val message: String = "This device cannot be registered",
) : AbstractServiceException()

/** The member already has the maximum number of registered devices. Nothing is removed automatically. */
@RpcServiceException
class PushDeviceLimitReachedException(
    override val message: String = "Too many registered devices",
) : AbstractServiceException()

// ---- V1.9.380: group chats. Fixed texts, never an id, a name or a role. ----

/**
 * A group chat (or one of its messages) cannot be reached: unknown, malformed, foreign, dissolved or left group, and a foreign or unknown
 * message, and a message frozen by an open report -- ALL answered identically (no existence oracle).
 */
@RpcServiceException
class GroupChatUnavailableException(
    override val message: String = "This group is not available",
) : AbstractServiceException()

/** A group invitation cannot be answered: unknown, foreign, already answered, withdrawn, or of a dissolved group -- ALL answered identically. */
@RpcServiceException
class GroupChatInvitationUnavailableException(
    override val message: String = "This invitation is not available",
) : AbstractServiceException()

/** The group chats are switched off on this instance. */
@RpcServiceException
class GroupChatDisabledException(
    override val message: String = "Group chats are not enabled",
) : AbstractServiceException()

/** The group has the maximum number of members (open invitations count). */
@RpcServiceException
class GroupChatFullException(
    override val message: String = "This group is full",
) : AbstractServiceException()

/** The caller already owns the maximum number of active groups. */
@RpcServiceException
class GroupChatOwnedLimitException(
    override val message: String = "Too many groups owned",
) : AbstractServiceException()

/** The caller is already in the maximum number of groups. */
@RpcServiceException
class GroupChatMembershipLimitException(
    override val message: String = "Too many group memberships",
) : AbstractServiceException()

/**
 * V1.9.396 -- a ballot arrived at or after the voting deadline of its vote, election or consensus round. A type of its own (Kilua RPC
 * transports only the exception type, never the text): the client shows a fixed sentence.
 */
@RpcServiceException
class DecisionDeadlinePassedException(
    override val message: String = "",
) : AbstractServiceException()

/**
 * V1.9.397 -- a form submission the server refuses for a reason the person can act on, carried as code + field (+ row) so that the
 * client shows its own translated sentence at the right place (Kilua RPC does transmit non-message fields, see `ProbeCodedConflictException`).
 * [code] is a `FormRefusalCode` name, [field] a `FormRefusalField` name; [message] is a fixed English diagnostic without ids. Deliberately
 * NOT a subtype of `ConflictException`/`BadRequestException`: a server-side `catch` of those must never swallow a form refusal.
 */
@RpcServiceException
class FormRefusalException(
    override val message: String = "",
    val code: String = "",
    val field: String? = null,
    val row: Int? = null,
) : AbstractServiceException()

/**
 * V1.9.399 -- the booking date lies in a closed fiscal year. [lockedThrough] is the ISO date of the last closed day; [draft] marks the
 * attempt to post a stored draft (other sentence on the client). Not a subtype of `ConflictException`, so no `catch` swallows it.
 */
@RpcServiceException
class FiscalPeriodLockedException(
    override val message: String = "The fiscal year is closed",
    val lockedThrough: String = "",
    val draft: Boolean = false,
) : AbstractServiceException()

/** V1.9.399 -- the fiscal year changed since the caller loaded it (another confirm, reject, withdraw or request won). */
@RpcServiceException
class FiscalYearStateChangedException(
    override val message: String = "The fiscal year changed, please reload",
) : AbstractServiceException()

/** V1.9.399 -- the person who requested the close may not confirm or reject it. */
@RpcServiceException
class FiscalYearFourEyesException(
    override val message: String = "A second person must decide on this request",
) : AbstractServiceException()

/** V1.9.399 -- [reason] is NOT_OLDEST_OPEN, YEAR_NOT_ENDED, NOTHING_TO_CLOSE or NOT_LATEST_CLOSED. */
@RpcServiceException
class FiscalYearNotClosableException(
    override val message: String = "This fiscal year cannot be changed now",
    val reason: String = "",
) : AbstractServiceException()

/** V1.9.399 -- the request id was already used with other content (or by another person). */
@RpcServiceException
class JournalRequestIdConflictException(
    override val message: String = "This booking was already submitted with different data",
) : AbstractServiceException()

@RpcServiceException
class JournalEntryAlreadyReversedException(
    override val message: String = "This booking is already reversed",
) : AbstractServiceException()

@RpcServiceException
class ReversalOfReversalException(
    override val message: String = "A reversal cannot be reversed",
) : AbstractServiceException()

/** V1.9.399 -- the entry belongs to another workflow and cannot be reversed by hand. [origin] is the server's origin name. */
@RpcServiceException
class SourceOwnedJournalEntryException(
    override val message: String = "This booking belongs to another workflow",
    val origin: String = "",
    val hasSourceWorkflow: Boolean = false,
) : AbstractServiceException()

/** V1.9.399 -- [reason] is BEFORE_ORIGINAL, IN_FUTURE or OTHER_YEAR_FOR_DONATION. */
@RpcServiceException
class ReversalDateInvalidException(
    override val message: String = "Invalid reversal date",
    val reason: String = "",
) : AbstractServiceException()

/**
 * V1.9.400 -- the caller's OWN cash audit grant cannot be used right now. [reason] is EXPIRED, REVOKED, NOT_YET_VALID or
 * NO_LONGER_ELIGIBLE. It only ever describes the caller's own record; a foreign or unknown grant id answers like a missing one.
 */
@RpcServiceException
class CashAuditGrantUnavailableException(
    override val message: String = "This cash audit access is not available",
    val reason: String = "",
) : AbstractServiceException()

/** V1.9.400 -- the chosen member cannot be a cash auditor. [reason] is NOT_ACTIVE_MEMBER, HAS_OFFICE or CHAPTER_TREASURER. */
@RpcServiceException
class CashAuditTargetNotEligibleException(
    override val message: String = "This member cannot be a cash auditor",
    val reason: String = "",
) : AbstractServiceException()

/** V1.9.400 -- the member already holds a valid grant for that fiscal year. */
@RpcServiceException
class CashAuditGrantExistsException(
    override val message: String = "There is already a valid access for this year",
) : AbstractServiceException()

/** V1.9.400 -- the grant changed meanwhile (revoked or signed off), reload. */
@RpcServiceException
class CashAuditGrantChangedException(
    override val message: String = "The access changed, please reload",
) : AbstractServiceException()

/** V1.9.400 -- a donation that is already part of a collective receipt may not get an individual receipt. [date] is the issue date. */
@RpcServiceException
class DonationAlreadyCollectivelyCertifiedException(
    override val message: String = "This donation is already certified in a collective receipt",
    val date: String = "",
    val collectiveReceiptId: String = "",
) : AbstractServiceException()

/** V1.9.404 -- neither half of a reversal pair gets a donation receipt, on any path. */
@RpcServiceException
class ReversedDonationReceiptException(
    override val message: String = "A reversed donation gets no donation receipt",
) : AbstractServiceException()

/** V1.9.400 -- a certified donation may not be reversed. */
@RpcServiceException
class CertifiedDonationReversalException(
    override val message: String = "This donation is already certified and cannot be reversed",
) : AbstractServiceException()

/** V1.9.400 -- the collective receipt switch of the organisation is off. */
@RpcServiceException
class CollectiveReceiptsDisabledException(
    override val message: String = "Collective receipts are switched off",
) : AbstractServiceException()

/** V1.9.400 -- collective receipts exist only for calendar years that have ended. */
@RpcServiceException
class CollectiveReceiptYearNotEndedException(
    override val message: String = "The calendar year has not ended yet",
) : AbstractServiceException()

/** V1.9.400 -- the data changed since the preview. */
@RpcServiceException
class CollectiveReceiptPreviewStaleException(
    override val message: String = "The data changed since the preview, please preview again",
) : AbstractServiceException()

/** V1.9.400 -- a run of this year is still active. */
@RpcServiceException
class CollectiveReceiptRunActiveException(
    override val message: String = "A run for this year is still active",
) : AbstractServiceException()

/** V1.9.403 -- the password confirmation this action needs is missing, expired, used or for another object. */
@RpcServiceException
class StepUpRequiredException(
    override val message: String = "Password confirmation required",
    val purpose: String = "",
) : AbstractServiceException()

/** V1.9.403 -- why a federation / trust anchor action was refused; the client shows its own sentence for the code. */
enum class FederationRefusalCode {
    UNSAFE_URL,
    TOO_LONG,
    SELF,
    ACTOR_MISMATCH,
    INBOX_FOREIGN_HOST,
    UNREACHABLE,
    DUPLICATE,
    NOT_ALLOWED_STATE,
    RATE_LIMITED,
    TIMEOUT,
    LIMIT_REACHED,
    NOT_FOUND,
}

/** V1.9.403 -- [code] is a [FederationRefusalCode] name; [message] is a fixed English sentence without host, address or URI. */
@RpcServiceException
class FederationRefusalException(
    override val message: String = "",
    val code: String = "",
) : AbstractServiceException()
