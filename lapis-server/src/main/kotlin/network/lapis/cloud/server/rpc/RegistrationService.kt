package network.lapis.cloud.server.rpc
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.agreementtexts.AgreementMarkdown
import network.lapis.cloud.server.agreementtexts.AgreementTextResolver
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forMemberUpdate
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.FriendTermsAcknowledgmentTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.MembershipAgreementAcknowledgmentTable
import network.lapis.cloud.server.db.generated.RegionalChapterTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.keycloak.KeycloakConfig
import network.lapis.cloud.server.mail.FriendVerificationMailer
import network.lapis.cloud.server.mail.MailProviderState
import network.lapis.cloud.server.mail.MembershipDecisionMailer
import network.lapis.cloud.server.mail.NoOpMembershipDecisionMailer
import network.lapis.cloud.server.mail.NoOpPeerNotificationMailer
import network.lapis.cloud.server.mail.PeerNotificationMailer
import network.lapis.cloud.server.mail.RejectionVariant
import network.lapis.cloud.server.mail.isValidMailboxAddress
import network.lapis.cloud.server.member.FoundingMemberStore
import network.lapis.cloud.server.member.MemberCountryStore
import network.lapis.cloud.server.member.MemberStatusHistory
import network.lapis.cloud.server.member.MemberStatusHistorySource
import network.lapis.cloud.server.member.PeerNotifier
import network.lapis.cloud.server.memberbio.MemberPublicBioStore
import network.lapis.cloud.server.memberfinder.MemberFinderLifecycle
import network.lapis.cloud.server.memberphoto.MemberPhotoStore
import network.lapis.cloud.server.security.AccountRights
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.ESCALATED_ROLES
import network.lapis.cloud.server.security.FriendEmailVerificationTokenStore
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.PasswordHasher
import network.lapis.cloud.server.security.PasswordPolicy
import network.lapis.cloud.server.security.PeerGuard
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.peerGuarded
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.server.webhook.WebhookEventPublisher
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AdminCreateMemberInput
import network.lapis.cloud.shared.domain.AgreementTextKind
import network.lapis.cloud.shared.domain.CountryCodes
import network.lapis.cloud.shared.domain.FriendRegistrationInput
import network.lapis.cloud.shared.domain.FriendTermsDto
import network.lapis.cloud.shared.domain.MemberDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MembershipAgreementDto
import network.lapis.cloud.shared.domain.PeerAction
import network.lapis.cloud.shared.domain.RegionalChapterRefDto
import network.lapis.cloud.shared.domain.RegistrationInput
import network.lapis.cloud.shared.domain.WebhookEventType
import network.lapis.cloud.shared.rpc.AgreementTextOutdatedException
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.DecisionNotificationOutcome
import network.lapis.cloud.shared.rpc.IRegistrationService
import network.lapis.cloud.shared.rpc.MemberDecisionResultDto
import network.lapis.cloud.shared.rpc.MembershipApplicationClosedException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.RegionalChapterRequiredException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

private val REGISTRATION_BOARD_ROLES = arrayOf(AccountRole.BOARD, AccountRole.ADMIN)
// ESCALATED_ROLES moved to network.lapis.cloud.server.security.RequestContext (Welle V1.2.12) so
// MemberService's own peer-protection check can see it too -- see that val's own KDoc.

// [MemberTable.displayName] is `VARCHAR(200)` -- reject an overlong
// [FriendRegistrationInput.displayName] client-side AND server-side rather than letting Postgres
// throw. Review Runde 4 dedup: reuses MemberService's own MEMBER_DISPLAY_NAME_MAX_LENGTH (same
// package, no import needed) instead of a third independent `200` literal for the same column --
// see that constant's own KDoc for why a shared constant beats three literals silently drifting
// apart if the column were ever resized.

/**
 * V0.7.2 Beitritts-/Registrierungs-Workflow -- see [IRegistrationService] KDoc for the full
 * fachlich model.
 *
 * **Silence-is-approval does NOT apply here, by deliberate, documented decision.**
 * [ICrowdfundingService][network.lapis.cloud.shared.rpc.ICrowdfundingService]'s
 * `submitProject`/[CrowdfundingWeightDecay] gives a crowdfunding project a 14-day auto-approval
 * clock if the board never explicitly decides. Membership admission is NOT given the same
 * treatment: admitting a new member into a private-law contract (Satzung + membership rights --
 * voting, LTR participation, data access) is a more consequential, harder-to-undo decision than
 * approving a crowdfunding listing, and this codebase's own concept explicitly frames admission
 * as requiring the board's actual will, not its silence. [approveApplication]/[rejectApplication]
 * therefore have NO auto-approval fallback: an [MemberStatus.APPLICATION] application stays pending
 * indefinitely until a BOARD/ADMIN account actually decides it.
 *
 * **Concurrency: row-lock + compare-and-swap, IDENTICAL contract to
 * [CrowdfundingService.approveProject]/`rejectProject`.** [requireApplicationRow] is called with
 * `forUpdate = true`, taking a row-level lock on the applicant BEFORE re-reading its status -- so
 * a second, concurrent board decision on the SAME applicant (one caller approving while another
 * rejects) blocks until the first commits, then re-reads the now-decided status and fails the
 * `APPLICATION` check instead of silently racing. The `UPDATE` itself is additionally a
 * compare-and-swap (`status eq APPLICATION` in the WHERE clause, checked-for-zero afterwards) as
 * defense in depth against the same lost-update.
 *
 * **Concurrent-duplicate-registration race (V0.13.1).** [registerApplication]/[registerFriend]'s
 * own `alreadyExists` pre-check (see each method's KDoc "account-enumeration hardening") is racy
 * under concurrency on its own, same "pre-check is racy, the DB-level UNIQUE is the real backstop"
 * shape [AccountingService.createLedgerAccount]/[PoliticianService.grantPoliticianStatus] already
 * establish for THEIR OWN first-write races: two simultaneous requests with the SAME email can both
 * observe `alreadyExists == false` before either commits, and the loser's `MemberTable.insert` then
 * violates the table's `UNIQUE(email)` constraint (`V1__baseline.sql` line 101) instead of the
 * pre-check catching it. Both methods catch the resulting [ExposedSQLException] around their own
 * insert sequence and treat it EXACTLY like the synchronous `alreadyExists` branch -- a silent
 * no-op, not a rethrown error -- because the winner of the race already created the account in full;
 * surfacing a 500 (or any different response) to the loser would both be a wrong error AND reopen
 * the very enumeration-hardening timing/response-shape guarantee this class's KDoc "account-
 * enumeration hardening" documents. No retry is needed (unlike
 * [PoliticianService.grantPoliticianStatus]'s idempotent-upsert retry) because there is nothing left
 * for the loser to converge to -- the winner's row already IS the final state. Each try block wraps
 * ALL of that path's inserts (not just the first), because a Postgres transaction is aborted after
 * the FIRST failing statement -- any further statement on the same connection would itself throw
 * (a different, unrelated error) rather than silently no-op, so the whole insert sequence must share
 * one catch, exactly mirroring how [ElectionService.castElectionBallot]'s own multi-insert
 * ballot-casting path wraps its whole insert sequence in one try block for the identical reason.
 *
 * **Keycloak mode (V1.7.1b review fix).** Both self-registration paths below
 * ([registerApplication]/[registerFriend]) hash and persist a local password as part of creating
 * the account. When Keycloak has taken over authentication (`keycloakConfig.enabled`), that
 * password is worse than useless: `AuthRoutes.kt`'s `keycloakBlocksLogin` refuses local-password
 * login for any non-admin account, and the `/api/auth/password-reset` endpoints are a flat 404 in
 * Keycloak mode -- so a self-registered account would be created successfully, report success to the caller, and
 * then be permanently unable to log in, with no error ever shown to the user or the operator. Both
 * methods now reject up front instead, with a [ConflictException] explaining that account creation
 * happens via manual admin linking instead (see [KeycloakAccountLinker][network.lapis.cloud.server.keycloak.KeycloakAccountLinker]
 * KDoc "Never creates a member" -- the manual-linking admin panel itself is Wave 2, not yet built).
 *
 * **`internal constructor`.** [keycloakConfig]'s type (`KeycloakConfig`) is itself `internal` (see
 * that class's own KDoc), so the primary constructor cannot stay implicitly public
 * (`EXPOSED_PARAMETER_TYPE`). Same-module callers (`Application.kt`'s `registerService` wiring, and
 * every test in `lapis-server`'s own test source set) are unaffected -- `internal` is visible
 * across main/test within one Gradle module.
 */
class RegistrationService internal constructor(
    private val call: ApplicationCall,
    private val registrationRateLimiter: LoginRateLimiter,
    /**
     * V0.11.0 FRIEND self-registration -- a SEPARATE [LoginRateLimiter] instance from
     * [registrationRateLimiter] on purpose: friend-signup spam must never exhaust the membership-
     * application budget (or vice versa). Failure-window limiter, same shape/idiom as
     * [registrationRateLimiter].
     */
    private val friendRegistrationRateLimiter: LoginRateLimiter,
    /**
     * V0.11.0 -- hard per-IP request-rate cap on top of [friendRegistrationRateLimiter].
     * [FederationInboxRateLimiter] counts EVERY request (not just failures) and is the right tool
     * for an open, unauthenticated, spam-prone endpoint -- same reasoning
     * `POST /federation/oidc/register` already applies.
     */
    private val friendSignupIpRateLimiter: FederationInboxRateLimiter,
    private val friendRegistrationConfig: FriendRegistrationConfig = FriendRegistrationConfig.load(),
    /**
     * V1.2.3: no default value on purpose (a pre-existing gap this wave fixes -- `Application.kt`'s
     * `registerService(IRegistrationService::class) { ... }` call site used to construct this class
     * WITHOUT this parameter, silently falling back to `NoOpFriendVerificationMailer` even though a
     * real `SmtpFriendVerificationMailer` existed and was wired up elsewhere. The compiler now
     * enforces the wiring instead of allowing a silent default.
     */
    private val friendVerificationMailer: FriendVerificationMailer,
    /**
     * Review finding 3 fix (V1.7.1b): default-constructs its own [KeycloakConfig.load] like
     * [network.lapis.cloud.server.routes.registerAuthRoutes]'s own `keycloakConfig` parameter does,
     * so existing call sites/tests that don't pass one keep working unchanged. When Keycloak mode
     * is enabled, [registerApplication]/[registerFriend] reject up front instead of hashing and
     * persisting a local password for an account that can never actually log in with it (Keycloak
     * mode blocks non-admin local-password login, see `AuthRoutes.kt`'s `keycloakBlocksLogin`) and
     * cannot reset it either (the password-reset endpoints are 404 in Keycloak mode) -- see class
     * KDoc "Keycloak mode" below for the full reasoning.
     */
    private val keycloakConfig: KeycloakConfig = KeycloakConfig.load(),
    /**
     * Review-fix (V1.9.13): default-constructs its own [RegionalChapterEnforcementConfig.load]
     * like [keycloakConfig] above, so existing call sites/tests that don't pass one keep working
     * unchanged (and get the safe, enforcement-OFF default). See that class's own KDoc for why the
     * hard chapter-selection requirement defaults to off.
     */
    private val regionalChapterEnforcementConfig: RegionalChapterEnforcementConfig = RegionalChapterEnforcementConfig.load(),
    /**
     * Welle V1.9.57 "Admin-Peer-Schutz" -- tells every other administrator when [createMemberDirect] creates a new one. Default
     * no-op on purpose (existing call sites/tests unchanged); `Application.kt` passes the SMTP implementation.
     */
    peerNotificationMailer: PeerNotificationMailer = NoOpPeerNotificationMailer,
    peerMailProviderState: MailProviderState = MailProviderState.NotConfigured,
    /**
     * V1.9.118 -- the optional "your application was approved / not approved" mail. Default no-op (existing call sites/tests
     * unchanged, outcome `MAIL_DISABLED`); `Application.kt` passes the SMTP implementation when SMTP is configured.
     */
    private val membershipDecisionMailer: MembershipDecisionMailer = NoOpMembershipDecisionMailer,
) : IRegistrationService {
    private val peerNotifier = PeerNotifier(mailer = peerNotificationMailer, mailProviderState = peerMailProviderState)

    /** V1.9.134 -- the live text: the published version with the highest sequence number, else the built-in placeholder. Never the draft. */
    override suspend fun getMembershipAgreement(): MembershipAgreementDto {
        requireMembershipApplicationEnabled()
        return AgreementTextResolver.current(kind = AgreementTextKind.MEMBERSHIP).let {
            MembershipAgreementDto(
                version = it.versionLabel,
                text = it.body,
                sha256 = it.sha256,
                format = it.format,
                renderedHtml = AgreementMarkdown.htmlFor(format = it.format, body = it.body),
            )
        }
    }

    /**
     * V1.9.315 -- FIRST statement of every self-service path that creates a membership application. Strict read (no fallback): a DB failure
     * fails the call. Constant answer, independent of the input: no DB write, no rate-limiter entry, no existence/timing leak.
     */
    private fun requireMembershipApplicationEnabled() {
        if (!transaction { MembershipApplicationStore.load() }) throw MembershipApplicationClosedException()
    }

    override suspend fun listRegionalChapterOptions(): List<RegionalChapterRefDto> =
        transaction {
            RegionalChapterTable
                .selectAll()
                .orderBy(RegionalChapterTable.name)
                .map { RegionalChapterRefDto(id = it[RegionalChapterTable.id].toString(), name = it[RegionalChapterTable.name]) }
        }

    /**
     * Account-enumeration hardening (a deliberate extension beyond what login/password-reset
     * strictly require, see [IRegistrationService.registerApplication] KDoc): a duplicate email
     * gets the IDENTICAL success response as a genuinely new application, no row created, no
     * distinguishing error. Rate-limited by BOTH normalized email and client IP, same
     * `checkAllowed`/`recordFailure` pattern
     * [network.lapis.cloud.server.routes.registerAuthRoutes]'s login endpoint already establishes
     * (reusing the same [LoginRateLimiter] class, a fresh instance for this endpoint).
     */
    override suspend fun registerApplication(input: RegistrationInput) {
        requireMembershipApplicationEnabled()
        // Review finding 3 fix -- see constructor KDoc "Keycloak mode". Checked first, before any
        // rate-limiting/validation work: a local password created here can never be used to log in
        // once Keycloak mode is on, so reject cleanly instead of silently producing a permanently
        // unusable account.
        if (keycloakConfig.enabled) {
            throw ConflictException(
                "Self-registration with a local password is disabled while Keycloak login is active -- " +
                    "please contact the administration to have your account created and linked manually.",
            )
        }
        val normalizedEmail = input.email.trim().lowercase()
        val emailKey = "email:$normalizedEmail"
        val ipKey = "ip:${call.request.origin.remoteHost}"
        if (!registrationRateLimiter.checkAllowed(emailKey) || !registrationRateLimiter.checkAllowed(ipKey)) {
            throw ConflictException("Too many registration attempts -- try again later")
        }
        registrationRateLimiter.recordFailure(emailKey)
        registrationRateLimiter.recordFailure(ipKey)

        if (!AgreementTextResolver.matchesCurrent(
                kind = AgreementTextKind.MEMBERSHIP,
                version = input.agreementVersion,
                sha256 = input.agreementSha256,
            )
        ) {
            throw AgreementTextOutdatedException()
        }
        if (input.displayName.isBlank()) throw ConflictException("displayName must not be blank")
        // CRLF-log-injection fix (security-review, V1.2.3): reject a malformed email BEFORE it is
        // ever persisted into MemberTable -- see `isValidMailboxAddress` KDoc "Promoted to a
        // top-level `internal` function" for the full attack chain this closes (an unauthenticated
        // \r/\n-bearing email otherwise survives into every later password-reset/FRIEND-verification
        // log line for this row via MailDispatcher.enqueue's maskEmailForLogging call).
        if (!isValidMailboxAddress(normalizedEmail)) throw ConflictException("email is not a valid mailbox address")
        // V1.9.141 -- optional country / nationality. Validated HERE, before the transaction, before the password hash and
        // before the alreadyExists branch: an application with invalid codes is rejected identically for a new and for an
        // already-registered email, so this validation cannot become an account-enumeration oracle. Value-free messages.
        val validatedCountry = requireValidOptionalCountry(input.countryCode)
        val validatedNationalities = requireValidOptionalNationalities(input.nationalityCodes)
        PasswordPolicy.validate(newPassword = input.password, email = normalizedEmail)

        val now = nowLocalDateTime()
        // Timing-oracle fix (same shape as the FRIEND-wave security-audit F1 finding, see
        // registerFriend KDoc): hash the password BEFORE the transaction, unconditionally, instead
        // of inside the "new member" branch below. bcrypt (PasswordHasher.hash, ~250ms at
        // BCRYPT_COST) previously ran ONLY on the newly-created-application path -- the duplicate-
        // email no-op below returned after a single, sub-millisecond SELECT COUNT. Status code and
        // body are identical either way, but the ~250ms/~1ms response-time gap was itself a side
        // channel that let an attacker enumerate this political party's membership-applicant roster
        // via latency alone, without ever looking at the response body.
        val passwordHash = PasswordHasher.hash(input.password)
        transaction {
            // Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" -- validated BEFORE the
            // alreadyExists check, same "reject malformed/incomplete input before doing any work"
            // posture as every other validation in this method. See
            // `requireValidRegionalChapterSelection` KDoc; a chapter deleted concurrently between
            // this read and the insert below is a narrow race, caught (best-effort) alongside the
            // email-uniqueness race below.
            val resolvedChapterId = requireValidRegionalChapterSelection(input.regionalChapterId)

            val alreadyExists = MemberTable.selectAll().where { MemberTable.email.lowerCase() eq normalizedEmail }.count() > 0
            // See class/interface KDoc "account-enumeration hardening" -- silent no-op, identical
            // response either way.
            if (alreadyExists) return@transaction

            val memberId = Uuid.random()
            try {
                MemberTable.insert {
                    it[id] = memberId
                    it[displayName] = input.displayName
                    it[email] = normalizedEmail
                    it[status] = MemberStatus.APPLICATION
                    it[joinedAt] = OrganizationTimeZone.dateOf(now)
                    it[membershipTierId] = null
                    it[regionalChapterId] = resolvedChapterId
                }
                // V1.9.141 -- optional country / nationalities of the applicant. The member row was just inserted in THIS
                // transaction (nobody else can hold or contend its lock), so the store's lock precondition holds. A new row has no
                // legacy text to clear. Normalised, deduplicated codes cannot violate the (member_id, country_code) primary key, so
                // the ExposedSQLException catch below keeps meaning "UNIQUE(email) race" only.
                if (validatedCountry != null) MemberCountryStore.setCountry(memberId = memberId, code = validatedCountry)
                if (validatedNationalities.isNotEmpty()) {
                    MemberCountryStore.replaceNationalities(memberId = memberId, codes = validatedNationalities, clearLegacy = false)
                }
                // Welle V1.9.59 -- the status history starts with the member row (same transaction, member row just inserted).
                MemberStatusHistory.recordLocked(
                    memberId = memberId,
                    newStatus = MemberStatus.APPLICATION,
                    now = now,
                    source = MemberStatusHistorySource.LIVE,
                )
                AccountTable.insert {
                    it[id] = Uuid.random()
                    it[AccountTable.memberId] = memberId
                    AccountRights.writeInitial(stmt = it, baseRole = AccountRole.MEMBER, isAdmin = false, now = null)
                    it[roleChangedAt] = now
                    it[AccountTable.passwordHash] = passwordHash
                }
                MembershipAgreementAcknowledgmentTable.insert {
                    it[id] = Uuid.random()
                    it[MembershipAgreementAcknowledgmentTable.memberId] = memberId
                    it[acknowledgedAt] = now
                    it[agreementVersion] = input.agreementVersion
                    it[agreementSha256] = input.agreementSha256
                }
            } catch (e: ExposedSQLException) {
                // Concurrent-duplicate-registration race -- see class KDoc "Concurrent-duplicate-
                // registration race" for the full reasoning. The ONLY constraint that can plausibly
                // fire for a freshly-`Uuid.random()`-minted memberId inserted first into MemberTable
                // (whose sole UNIQUE constraint besides its own primary key is `email`) and then
                // referenced-but-never-duplicated by AccountTable/MembershipAgreementAcknowledgmentTable
                // is MemberTable's `UNIQUE(email)` -- so, per this codebase's established "narrowly-
                // scoped try block, no further discrimination" idiom (see
                // AccountingService.createLedgerAccount/PoliticianService.grantPoliticianStatus/
                // ElectionService.castElectionBallot), a caught violation here always means "someone
                // else won the race for this email". Silent no-op, NOT a rethrow -- same response as
                // the synchronous alreadyExists branch above.
            }
        }
    }

    /** V1.9.141 -- blank/`null` = not given; otherwise a selectable country code. Value-free rejection. */
    private fun requireValidOptionalCountry(raw: String?): String? {
        if (raw == null || raw.isBlank()) return null
        val code = CountryCodes.normalizeCode(raw)
        if (code == null || CountryCodes.validateCountry(code) != null) throw BadRequestException("invalid country selection")
        return code
    }

    /** V1.9.141 -- empty = not given; otherwise normalised (upper case, deduplicated, sorted) and checked. Value-free rejection. */
    private fun requireValidOptionalNationalities(raw: List<String>): List<String> =
        when (val selection = CountryCodes.normalizeNationalities(raw)) {
            is CountryCodes.NationalitySelection.Valid -> selection.codes
            is CountryCodes.NationalitySelection.Invalid -> throw BadRequestException("invalid nationality selection")
        }

    override suspend fun listPendingApplications(): List<MemberDto> {
        val current = resolveCurrentMember(call)
        current.requireRole(*REGISTRATION_BOARD_ROLES)
        return transaction {
            (MemberTable innerJoin AccountTable)
                .selectAll()
                .where { MemberTable.status eq MemberStatus.APPLICATION }
                .orderBy(MemberTable.joinedAt)
                .toList()
                .let { rows ->
                    // Welle V1.9.121: one batch query for the nationality codes (no N+1).
                    val nationalities = MemberCountryStore.loadNationalities(rows.map { it[MemberTable.id] })
                    rows.map { it.toMemberDto(nationalities[it[MemberTable.id]].orEmpty()) }
                }
        }
    }

    override suspend fun approveApplication(
        memberId: String,
        notify: Boolean,
        mailLanguage: String,
    ): MemberDecisionResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*REGISTRATION_BOARD_ROLES)
        val targetId = memberId.toMemberUuidOrThrow()
        val now = nowLocalDateTime()
        val (member, recipient) =
            approveInTransaction(targetId = targetId, memberId = memberId, now = now, current = current)
        // After the commit, outside the member row lock: a mail problem can never undo or block the decision.
        val outcome =
            notifyDecision(notify = notify, recipient = recipient) { mailer ->
                mailer.sendApproved(email = recipient.email, displayName = recipient.displayName, language = mailLanguage)
            }
        return MemberDecisionResultDto(member = member, notification = outcome)
    }

    private fun approveInTransaction(
        targetId: Uuid,
        memberId: String,
        now: LocalDateTime,
        current: CurrentMember,
    ): Pair<MemberDto, DecisionRecipient> =
        transaction {
            val applicationRow = requireApplicationRow(id = targetId, forUpdate = true)
            // Welle V1.9.13 -- see `requireRegionalChapterBeforeActivation` KDoc. In practice
            // already satisfied by `registerApplication`'s own equivalent check for a
            // self-registered applicant -- this call is the backstop for every OTHER path onto
            // APPLICATION (there is none today besides `registerApplication`, but the check costs
            // nothing and closes the gap structurally rather than by convention).
            requireRegionalChapterBeforeActivation(memberId = targetId, enabled = regionalChapterEnforcementConfig.enabled)
            val updated =
                MemberTable.update({
                    (MemberTable.id eq targetId) and (MemberTable.status eq MemberStatus.APPLICATION)
                }) {
                    it[status] = MemberStatus.ACTIVE
                    it[reviewedBy] = current.memberId
                    it[reviewedAt] = now
                }
            if (updated == 0) {
                throw ConflictException("Application $memberId was concurrently decided -- retry")
            }
            // Welle V1.9.59 -- status history, after the successful write, under the member row lock taken above.
            MemberStatusHistory.recordLocked(
                memberId = targetId,
                newStatus = MemberStatus.ACTIVE,
                now = now,
                source = MemberStatusHistorySource.LIVE,
            )
            // Welle V1.3.2 "Webhooks" (ausgehend), D8 -- the APPLICATION -> ACTIVE transition this
            // function performs is a raw MemberTable.update, NOT a call into
            // MemberService.updateMemberStatus (MemberStatusTransitions.allowedTargets(APPLICATION)
            // is deliberately empty -- applications have their own dedicated approve/reject
            // workflow, see that object's KDoc), so MemberService's own D8 hook (guarded by
            // `newStatus == MemberStatus.ACTIVE`) structurally never fires for this, the MOST COMMON
            // path a new member reaches ACTIVE (self-registration, then BOARD approval). Firing it
            // HERE closes that gap: GET /api/v1/members/{id} hard-filters on ACTIVE, so this is
            // exactly the moment this member becomes visible on that endpoint -- identical semantics
            // to MemberService.updateMemberStatus's own D8 comment, just for the other code path
            // that can produce the same transition.
            WebhookEventPublisher.publish(eventType = WebhookEventType.MEMBER_CREATED, entityId = targetId, occurredAt = now)
            loadMember(targetId) to
                DecisionRecipient(email = applicationRow[MemberTable.email], displayName = applicationRow[MemberTable.displayName])
        }

    /** The applicant's own stored address and name, read inside the decision transaction. Never logged. */
    private class DecisionRecipient(
        val email: String,
        val displayName: String,
    )

    /**
     * V1.9.118 -- the notification step of a membership decision, run AFTER the commit. Order of checks: not requested, mail not
     * configured, no valid address, then the send itself (a refused enqueue or any exception is `FAILED`). The decision is never
     * affected. Logs only the outcome -- never the address, name or an exception message.
     */
    private fun notifyDecision(
        notify: Boolean,
        recipient: DecisionRecipient,
        send: (MembershipDecisionMailer) -> Boolean,
    ): DecisionNotificationOutcome {
        val outcome =
            when {
                !notify -> DecisionNotificationOutcome.NOT_REQUESTED
                !membershipDecisionMailer.deliveryConfigured -> DecisionNotificationOutcome.MAIL_DISABLED
                recipient.email.isBlank() || !isValidMailboxAddress(recipient.email) -> DecisionNotificationOutcome.NO_VALID_ADDRESS
                else ->
                    try {
                        if (send(membershipDecisionMailer)) DecisionNotificationOutcome.QUEUED else DecisionNotificationOutcome.FAILED
                    } catch (e: Exception) {
                        logger.error { "membership decision notification threw ${e::class.simpleName}" }
                        DecisionNotificationOutcome.FAILED
                    }
            }
        logger.info { "membership decision notification outcome=$outcome" }
        return outcome
    }

    /**
     * BOARD/ADMIN-only rejection of an [MemberStatus.APPLICATION] applicant -- see
     * [IRegistrationService.rejectApplication] KDoc. Every live session the applicant already
     * established (while still APPLICATION) is revoked after the transaction commits, mirroring
     * [leaveMembership]'s "revoke after commit, outside the lock" placement -- once REJECTED, the
     * applicant must not remain logged in anywhere. Closes the session-hygiene gap the V0.7.2
     * ANTRAG-membership-gate audit (commit 5082d55) found and deliberately deferred; complementary
     * to, not a replacement for, `AuthRoutes.kt`'s login gate, which independently blocks a NEW login
     * for a REJECTED account but does nothing about a session that already existed before this
     * decision.
     *
     * V0.11.0: a friend-originated application (`MemberTable.friendSince != null`) falls back to
     * [MemberStatus.FRIEND] rather than [MemberStatus.REJECTED] -- see [MemberDto.friendSince] KDoc
     * "load-bearing". Rejecting a plain [MemberStatus.APPLICATION] that never had a friend account
     * (`friendSince == null`) is unaffected and still lands on [MemberStatus.REJECTED] exactly as
     * before. Sessions are still revoked either way -- see class KDoc.
     *
     * V0.13.1 "stale roster" fix: also ends every open [network.lapis.cloud.server.db.generated
     * .CommitteeMembershipTable] row the applicant holds -- see [CommitteeSeatLifecycle]
     * KDoc. Runs for BOTH fallback branches (REJECTED and the FRIEND fallback above) -- an
     * APPLICATION applicant is not expected to already hold a Committee seat, but the cleanup is
     * applied defensively either way, same posture the FRIEND-fallback branch itself already takes
     * toward an unusual prior state.
     */
    override suspend fun rejectApplication(
        memberId: String,
        reason: String,
        notify: Boolean,
        mailLanguage: String,
    ): MemberDecisionResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*REGISTRATION_BOARD_ROLES)
        if (reason.isBlank()) throw ConflictException("rejectApplication requires a non-blank reason")
        val targetId = memberId.toMemberUuidOrThrow()
        val now = nowLocalDateTime()
        val result =
            peerGuarded(actor = current) {
                transaction {
                    val applicationRow = requireApplicationRow(id = targetId, forUpdate = true)
                    // Welle V1.9.57 "Admin-Peer-Schutz" -- an applicant who already holds an escalated account is handled by an ADMIN
                    // only, and rejecting (login-blocking) an ADMIN account follows the same approval rule as any other suspension.
                    val peerFacts =
                        PeerGuard.lockFactsAfterMemberLock(
                            targetId = targetId,
                            memberRow = applicationRow,
                            requesterId = current.memberId,
                        )
                    if (peerFacts.targetRole != null && peerFacts.targetRole in ESCALATED_ROLES) current.requireRole(AccountRole.ADMIN)
                    if (peerFacts.targetRole == AccountRole.ADMIN) {
                        PeerGuard.decideLocked(
                            actor = current,
                            targetId = targetId,
                            action = PeerAction.SUSPEND,
                            mailConfigured = false,
                            facts = peerFacts,
                        )
                    }
                    val fallbackStatus =
                        if (applicationRow[MemberTable.friendSince] != null) MemberStatus.FRIEND else MemberStatus.REJECTED
                    // V1.9.118: read INSIDE the transaction -- the applicant's address and name for the (later) notification.
                    val recipient =
                        DecisionRecipient(email = applicationRow[MemberTable.email], displayName = applicationRow[MemberTable.displayName])
                    val updated =
                        MemberTable.update({
                            (MemberTable.id eq targetId) and (MemberTable.status eq MemberStatus.APPLICATION)
                        }) {
                            it[status] = fallbackStatus
                            it[rejectionReason] = reason
                            it[reviewedBy] = current.memberId
                            it[reviewedAt] = now
                        }
                    if (updated == 0) {
                        throw ConflictException("Application $memberId was concurrently decided -- retry")
                    }
                    // V1.9.141 -- the purpose of the optional country / nationality (postal contact, Transparenzregister) ends with
                    // the rejection, so they are erased in the same transaction under the member row lock taken above (data minimisation).
                    MemberCountryStore.clearAll(targetId)
                    // Welle V1.9.59 -- status history, after the successful write, under the member row lock.
                    MemberStatusHistory.recordLocked(
                        memberId = targetId,
                        newStatus = fallbackStatus,
                        now = now,
                        source = MemberStatusHistorySource.LIVE,
                    )
                    // V0.13.1 "stale roster" fix / V1.9.102 -- same transaction as the status flip above, so a rejected applicant can never be
                    // observed still seated in a Committee. The reason is ALWAYS REJECTED, independent of the fallback status: a rejected
                    // former friend lands on FRIEND but must lose the seats exactly as before (decision F2).
                    val seatEnd =
                        CommitteeSeatLifecycle.endSeatsForStatusChange(
                            memberId = targetId,
                            newStatus = fallbackStatus,
                            reason = MemberStatus.REJECTED,
                            stichtag = OrganizationTimeZone.dateOf(now),
                            now = now,
                            actorMemberId = current.memberId,
                            actorRole = current.role,
                        )
                    // Phase 2 (audits of the ended seats): the last write of this transaction.
                    seatEnd.recordAudits()
                    Triple(loadMember(targetId), recipient, fallbackStatus)
                }
            }
        val (member, recipient, fallbackStatus) = result
        SessionStore.revokeAllForMember(memberId = targetId)
        // After the commit (and after the peer guard returned): a mail problem can never undo or block the decision.
        val variant = if (fallbackStatus == MemberStatus.FRIEND) RejectionVariant.FRIEND else RejectionVariant.REJECTED
        val outcome =
            notifyDecision(notify = notify, recipient = recipient) { mailer ->
                mailer.sendRejected(
                    email = recipient.email,
                    displayName = recipient.displayName,
                    variant = variant,
                    language = mailLanguage,
                )
            }
        return MemberDecisionResultDto(member = member, notification = outcome)
    }

    override suspend fun createMemberDirect(input: AdminCreateMemberInput): MemberDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*REGISTRATION_BOARD_ROLES)
        // ADMIN_ONLY for escalated roles -- same distinction
        // network.lapis.cloud.server.security.canAccessDocumentAtLevel already makes for
        // DocumentAccessLevel.ADMIN_ONLY vs. BOARD_ONLY, applied here to close an obvious
        // privilege-escalation path (a BOARD account minting a new ADMIN account).
        if (input.role in ESCALATED_ROLES) current.requireRole(AccountRole.ADMIN)
        if (input.role == AccountRole.ADMIN) {
            throw BadRequestException("ADMIN is a right, not a role: create the member first, then an administrator grants the right")
        }
        if (input.displayName.isBlank()) throw ConflictException("displayName must not be blank")
        val normalizedEmail = input.email.trim().lowercase()
        PasswordPolicy.validate(newPassword = input.temporaryPassword, email = normalizedEmail)

        val now = nowLocalDateTime()
        val created =
            transaction {
                // Welle V1.9.13 -- this path creates the member directly as ACTIVE, so this is
                // simultaneously the activation-rule check (equivalent to
                // requireRegionalChapterBeforeActivation, but as an INPUT validation here since the
                // row doesn't exist yet to check against).
                val resolvedChapterId = requireValidRegionalChapterSelection(input.regionalChapterId)

                val alreadyExists = MemberTable.selectAll().where { MemberTable.email.lowerCase() eq normalizedEmail }.count() > 0
                if (alreadyExists) throw ConflictException("A member with this email already exists")

                val memberId = Uuid.random()
                MemberTable.insert {
                    it[id] = memberId
                    it[displayName] = input.displayName
                    it[email] = normalizedEmail
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = OrganizationTimeZone.dateOf(now)
                    it[membershipTierId] = null
                    it[regionalChapterId] = resolvedChapterId
                }
                // Welle V1.9.59 -- the status history starts with the member row.
                MemberStatusHistory.recordLocked(
                    memberId = memberId,
                    newStatus = MemberStatus.ACTIVE,
                    now = now,
                    source = MemberStatusHistorySource.LIVE,
                )
                AccountTable.insert {
                    it[id] = Uuid.random()
                    it[AccountTable.memberId] = memberId
                    AccountRights.writeInitial(stmt = it, baseRole = input.role, isAdmin = false, now = null)
                    it[roleChangedAt] = now
                    it[passwordHash] = PasswordHasher.hash(input.temporaryPassword)
                }
                // Welle V1.3.2 "Webhooks" (ausgehend) -- this path creates the member directly as
                // ACTIVE (unlike self-registration/leaveMembership's own APPLICATION status, which
                // /api/v1/members never surfaces -- D8, deliberately NOT hooked here or in
                // RegistrationService.registerFriend).
                WebhookEventPublisher.publish(eventType = WebhookEventType.MEMBER_CREATED, entityId = memberId, occurredAt = now)
                loadMember(memberId)
            }
        // Welle V1.9.57 "Admin-Peer-Schutz" -- a new administrator appears at once (an ADMIN may create one): every OTHER
        // administrator is told, after the commit.
        if (input.role == AccountRole.ADMIN) {
            peerNotifier.newAdministrator(newAdminId = Uuid.parse(created.id), actorId = current.memberId, occurredAt = now)
        }
        return created
    }

    /**
     * Member-initiated, no board approval -- see [IRegistrationService.leaveMembership] KDoc.
     * Every one of the caller's live sessions is revoked (not just OTHER sessions, unlike
     * [AuthService.changePassword]) -- once WITHDRAWN, the former member must not remain
     * logged in anywhere.
     *
     * V0.13.1 "stale roster" fix: also ends every open [network.lapis.cloud.server.db.generated
     * .CommitteeMembershipTable] row the leaving member holds -- see
     * [CommitteeSeatLifecycle] KDoc. Without this, a member who left via this
     * self-service path kept showing up as an active Committee member in
     * [network.lapis.cloud.server.rpc.GovernanceService.listCommitteeMembers]`(activeOnly=true)`
     * despite no longer being a member at all.
     */
    override suspend fun leaveMembership(): MemberDto {
        val current = resolveCurrentMember(call)
        val now = nowLocalDateTime()
        val result =
            transaction {
                val updated =
                    MemberTable.update({
                        (MemberTable.id eq current.memberId) and (MemberTable.status eq MemberStatus.ACTIVE)
                    }) {
                        it[status] = MemberStatus.WITHDRAWN
                    }
                if (updated == 0) {
                    throw ConflictException("Not an active member -- already left, never approved, or rejected")
                }
                // Welle V1.9.59 -- status history, after the successful write (the UPDATE holds the member row lock).
                MemberStatusHistory.recordLocked(
                    memberId = current.memberId,
                    newStatus = MemberStatus.WITHDRAWN,
                    now = now,
                    source = MemberStatusHistorySource.LIVE,
                )
                // V0.13.1 "stale roster" fix / V1.9.102 -- same transaction as the status flip above, so a withdrawn member can never be
                // observed still seated in a Committee. Phase 1 only here; the audits (phase 2) follow after the last row-locking write below.
                val seatEnd =
                    CommitteeSeatLifecycle.endSeatsForStatusChange(
                        memberId = current.memberId,
                        newStatus = MemberStatus.WITHDRAWN,
                        reason = MemberStatus.WITHDRAWN,
                        stichtag = OrganizationTimeZone.dateOf(now),
                        now = now,
                        actorMemberId = current.memberId,
                        actorRole = current.role,
                    )
                // Welle V1.9.13, decision F1 -- see `revokeActiveRegionalChapterOfficerGrant` KDoc.
                // Self-service leave: actor IS the leaving member.
                revokeActiveRegionalChapterOfficerGrant(
                    memberId = current.memberId,
                    now = now,
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                )
                // Welle V1.9.19 -- a withdrawn member's PUBLISHED photo goes back to PRIVATE in the
                // same transaction (see MemberService.updateMemberStatus for the reasoning).
                MemberPhotoStore.revokePublicationOnStatusLoss(
                    memberId = current.memberId,
                    newStatus = MemberStatus.WITHDRAWN,
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    now = now,
                )
                // Welle V1.9.20 -- public short introduction + politician listing consent, same reasoning.
                MemberPublicBioStore.revokePublicationOnStatusLoss(
                    memberId = current.memberId,
                    newStatus = MemberStatus.WITHDRAWN,
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    now = now,
                )
                // V154 -- the founding-member label consent ends with the membership.
                FoundingMemberStore.revokePublicationOnStatusLoss(
                    memberId = current.memberId,
                    newStatus = MemberStatus.WITHDRAWN,
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    now = now,
                )
                // V1.9.144 -- the member finder consent ends with the membership.
                MemberFinderLifecycle.onStatusChange(memberId = current.memberId, newStatus = MemberStatus.WITHDRAWN, now = now)
                // Phase 2 of the seat hook -- the last audit writes of this transaction (AuditLogRecorder lock order).
                seatEnd.recordAudits()
                loadMember(current.memberId)
            }
        SessionStore.revokeAllForMember(memberId = current.memberId)
        return result
    }

    /** V1.9.134 -- see [getMembershipAgreement]. */
    override suspend fun getFriendTerms(): FriendTermsDto =
        AgreementTextResolver.current(kind = AgreementTextKind.FRIEND).let {
            FriendTermsDto(
                version = it.versionLabel,
                text = it.body,
                sha256 = it.sha256,
                format = it.format,
                renderedHtml = AgreementMarkdown.htmlFor(format = it.format, body = it.body),
            )
        }

    /**
     * V0.11.0 FRIEND self-registration -- see [IRegistrationService.registerFriend] KDoc. Mirrors
     * [registerApplication]'s rate-limiting/enumeration-hardening shape closely, on its OWN limiter
     * instances (see constructor KDoc), plus a global account cap ([FriendRegistrationConfig
     * .maxFriendAccounts]) [registerApplication] has no equivalent of (an applicant needs a board
     * to act; a friend needs nothing but this endpoint, so the unbounded-growth risk is real here in
     * a way it structurally isn't there).
     */
    override suspend fun registerFriend(input: FriendRegistrationInput) {
        // Review finding 3 fix -- see constructor KDoc "Keycloak mode" / registerApplication's
        // identical gate above. A FRIEND account is even more clearly affected than an APPLICATION
        // one: it is immediately usable-looking (no board approval step) but, in Keycloak mode,
        // just as unable to ever log in with the password this endpoint would otherwise set.
        if (keycloakConfig.enabled) {
            throw ConflictException(
                "Self-registration with a local password is disabled while Keycloak login is active -- " +
                    "please contact the administration to have your account created and linked manually.",
            )
        }
        // 1. Hard per-IP request-rate cap FIRST -- cheapest possible rejection for the highest-
        // volume abuse shape (see FederationInboxRateLimiter KDoc "counts EVERY request").
        val ipKey = "ip:${call.request.origin.remoteHost}"
        if (!friendSignupIpRateLimiter.checkAndRecord(ipKey)) {
            throw ConflictException("Too many registration attempts -- try again later")
        }

        val normalizedEmail = input.email.trim().lowercase()
        val emailKey = "email:$normalizedEmail"
        // 2. Failure-window limiter -- unconditional record idiom, same as registerApplication.
        if (!friendRegistrationRateLimiter.checkAllowed(emailKey) || !friendRegistrationRateLimiter.checkAllowed(ipKey)) {
            throw ConflictException("Too many registration attempts -- try again later")
        }
        friendRegistrationRateLimiter.recordFailure(emailKey)
        friendRegistrationRateLimiter.recordFailure(ipKey)

        if (!AgreementTextResolver.matchesCurrent(
                kind = AgreementTextKind.FRIEND,
                version = input.termsVersion,
                sha256 = input.termsSha256,
            )
        ) {
            throw AgreementTextOutdatedException()
        }
        if (input.displayName.isBlank()) throw ConflictException("displayName must not be blank")
        if (input.displayName.length > MEMBER_DISPLAY_NAME_MAX_LENGTH) {
            throw ConflictException("displayName must be at most $MEMBER_DISPLAY_NAME_MAX_LENGTH characters")
        }
        // CRLF-log-injection fix (security-review, V1.2.3): see registerApplication's identical
        // check for the full attack-chain writeup -- registerFriend is the unauthenticated, no-login
        // entry point the finding actually walked end to end (FriendEmailVerificationTokenStore
        // .createToken -> SmtpFriendVerificationMailer.send -> MailDispatcher.enqueue).
        if (!isValidMailboxAddress(normalizedEmail)) throw ConflictException("email is not a valid mailbox address")
        PasswordPolicy.validate(newPassword = input.password, email = normalizedEmail)

        val now = nowLocalDateTime()
        // Security-audit F1 fix: hash the password BEFORE the transaction, unconditionally, instead
        // of inside the "new member" branch below. bcrypt (PasswordHasher.hash, ~250ms at
        // BCRYPT_COST) previously ran ONLY on the newly-created-account path -- the duplicate-email
        // no-op below returned after a single, sub-millisecond SELECT COUNT. Status code and body are
        // identical either way, but the ~250ms/~1ms response-time gap was itself a side channel that
        // let an attacker enumerate this political party's FRIEND roster via latency alone, without
        // ever looking at the response body. Computing the hash here means BOTH paths -- duplicate
        // and new -- now pay the same dominant bcrypt cost before the transaction even starts.
        val passwordHash = PasswordHasher.hash(input.password)
        var newMemberId: Uuid? = null
        transaction {
            // Security-audit F2 fix: the global FRIEND-account cap is now checked BEFORE the
            // duplicate-email check (previously the reverse order). With duplicate-first, once the
            // cap was reached an existing email kept returning the silent-success no-op while a new
            // email started throwing ConflictException -- a binary, timing-independent oracle letting
            // an attacker probe "does email X already have a FRIEND account?" by first exhausting the
            // cap with throwaway registrations. Checking the cap first makes the ConflictException
            // fire identically for a duplicate OR a brand-new email once the cap is reached, closing
            // that oracle. Checked INSIDE the transaction so a burst of concurrent registrations near
            // the cap cannot all pass the check and all insert (a benign, self-correcting overshoot by
            // at most `concurrent request count` is acceptable for this soft cap; a hard guarantee
            // would need a locking counter row, not worth the complexity for a DoS-bound, not a
            // correctness-bound, limit).
            val currentFriendCount = MemberTable.selectAll().where { MemberTable.status eq MemberStatus.FRIEND }.count()
            if (currentFriendCount >= friendRegistrationConfig.maxFriendAccounts) {
                throw ConflictException("Too many FRIEND accounts already registered -- try again later")
            }

            // See class/interface KDoc "account-enumeration hardening" -- silent no-op, identical
            // response either way, same posture as registerApplication.
            val alreadyExists = MemberTable.selectAll().where { MemberTable.email.lowerCase() eq normalizedEmail }.count() > 0
            if (alreadyExists) return@transaction

            val memberId = Uuid.random()
            try {
                MemberTable.insert {
                    it[id] = memberId
                    it[displayName] = input.displayName
                    it[email] = normalizedEmail
                    it[status] = MemberStatus.FRIEND
                    it[joinedAt] = OrganizationTimeZone.dateOf(now)
                    it[membershipTierId] = null
                    it[friendSince] = OrganizationTimeZone.dateOf(now)
                }
                // Welle V1.9.59 -- the status history starts with the member row.
                MemberStatusHistory.recordLocked(
                    memberId = memberId,
                    newStatus = MemberStatus.FRIEND,
                    now = now,
                    source = MemberStatusHistorySource.LIVE,
                )
                AccountTable.insert {
                    it[id] = Uuid.random()
                    it[AccountTable.memberId] = memberId
                    AccountRights.writeInitial(stmt = it, baseRole = AccountRole.MEMBER, isAdmin = false, now = null)
                    it[roleChangedAt] = now
                    it[AccountTable.passwordHash] = passwordHash
                }
                // Deliberately NOT MembershipAgreementAcknowledgmentTable -- a FRIEND has not accepted
                // the Satzung, see FriendTermsAcknowledgmentTable KDoc (23-registration.kuml.kts).
                FriendTermsAcknowledgmentTable.insert {
                    it[id] = Uuid.random()
                    it[FriendTermsAcknowledgmentTable.memberId] = memberId
                    it[acknowledgedAt] = now
                    it[termsVersion] = input.termsVersion
                    it[termsSha256] = input.termsSha256
                }
                newMemberId = memberId
            } catch (e: ExposedSQLException) {
                // Concurrent-duplicate-registration race -- see class KDoc "Concurrent-duplicate-
                // registration race". Same reasoning as registerApplication's own catch: the only
                // constraint that can fire here is MemberTable's UNIQUE(email), silent no-op, NOT a
                // rethrow. newMemberId stays null, so the email-verification send below is correctly
                // skipped -- identical to the synchronous alreadyExists branch's behavior (see that
                // branch's own "createdMemberId != null" gate below).
            }
        }

        // Email verification (B6): only if a NEW row was actually created (never for the silent
        // duplicate-email no-op above -- sending a verification token there would leak, via a
        // side channel, that the email already belongs to an existing member, defeating the
        // enumeration hardening this whole method otherwise achieves).
        val createdMemberId = newMemberId
        if (createdMemberId != null) {
            val rawToken = FriendEmailVerificationTokenStore.createToken(createdMemberId)
            // V1.2.3: runCatching, not a bare call -- a misbehaving FriendVerificationMailer
            // implementation throwing here must never abort registration; the member/account row
            // is already committed by this point, so a mail-send failure is purely a delivery
            // problem, not a reason to fail the whole registerFriend call.
            runCatching { friendVerificationMailer.send(email = normalizedEmail, rawToken = rawToken) }
                .onFailure { e -> logger.error { "friendVerificationMailer.send threw: ${e::class.simpleName}" } }
        }
    }

    /**
     * V0.11.0 -- the CALLER's own `FRIEND -> APPLICATION` upgrade, see
     * [IRegistrationService.applyForMembership] KDoc. Sessions are deliberately NOT revoked (unlike
     * [rejectApplication]/[leaveMembership]) -- this is an upward transition by the member's own
     * will; forcing a re-login mid-conference would be user-hostile, and every gate re-reads status
     * per call anyway.
     */
    override suspend fun applyForMembership(
        agreementVersion: String,
        agreementSha256: String,
        regionalChapterId: String?,
    ): MemberDto {
        requireMembershipApplicationEnabled()
        val current = resolveCurrentMember(call)
        if (!AgreementTextResolver.matchesCurrent(
                kind = AgreementTextKind.MEMBERSHIP,
                version = agreementVersion,
                sha256 = agreementSha256,
            )
        ) {
            throw AgreementTextOutdatedException()
        }
        val now = nowLocalDateTime()
        return transaction {
            // Welle V1.9.13 -- see `requireValidRegionalChapterSelection` KDoc / F3.
            val resolvedChapterId = requireValidRegionalChapterSelection(regionalChapterId)
            MemberTable
                .selectAll()
                .where { MemberTable.id eq current.memberId }
                .forMemberUpdate()
                .singleOrNull() ?: throw NotFoundException("Member ${current.memberId} not found")
            val updated =
                MemberTable.update({
                    (MemberTable.id eq current.memberId) and (MemberTable.status eq MemberStatus.FRIEND)
                }) {
                    it[status] = MemberStatus.APPLICATION
                    it[MemberTable.regionalChapterId] = resolvedChapterId
                }
            if (updated == 0) {
                throw ConflictException("Not a FRIEND account -- already applied, or already a member")
            }
            // Welle V1.9.59 -- status history, after the successful write, under the member row lock taken above.
            MemberStatusHistory.recordLocked(
                memberId = current.memberId,
                newStatus = MemberStatus.APPLICATION,
                now = now,
                source = MemberStatusHistorySource.LIVE,
            )
            MembershipAgreementAcknowledgmentTable.insert {
                it[id] = Uuid.random()
                it[MembershipAgreementAcknowledgmentTable.memberId] = current.memberId
                it[acknowledgedAt] = now
                it[MembershipAgreementAcknowledgmentTable.agreementVersion] = agreementVersion
                it[MembershipAgreementAcknowledgmentTable.agreementSha256] = agreementSha256
            }
            loadMember(current.memberId)
        }
    }

    // ── Internal helpers ──────────────────────────────────────────────────────────────────

    /** [forUpdate] takes a `forMemberUpdate()` row lock on this member before returning it -- required by [approveApplication]/[rejectApplication], see class KDoc "Concurrency". */
    private fun requireApplicationRow(
        id: Uuid,
        forUpdate: Boolean = false,
    ): ResultRow {
        val query = MemberTable.selectAll().where { MemberTable.id eq id }
        val row = (if (forUpdate) query.forMemberUpdate() else query).singleOrNull() ?: throw NotFoundException("Member $id not found")
        if (row[MemberTable.status] != MemberStatus.APPLICATION) {
            throw ConflictException("Member $id is not a pending application (status=${row[MemberTable.status]})")
        }
        return row
    }

    private fun loadMember(id: Uuid): MemberDto =
        (MemberTable innerJoin AccountTable)
            .selectAll()
            .where { MemberTable.id eq id }
            .single()
            .toMemberDto()

    private fun String.toMemberUuidOrThrow(): Uuid =
        runCatching { Uuid.parse(this) }.getOrElse { throw NotFoundException("Invalid id: $this") }

    private fun nowLocalDateTime(): LocalDateTime = DbClock.nowLocalDateTime()

    /**
     * Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" -- resolves and validates a
     * caller-supplied [regionalChapterId] for [registerApplication]/[createMemberDirect]/
     * [applyForMembership]. Must be called from inside the caller's open transaction. A
     * non-null id is ALWAYS validated (must parse, must reference an existing chapter) regardless
     * of [regionalChapterEnforcementConfig] -- that flag only controls whether OMITTING a selection
     * is rejected once chapters exist. Required once at least one `regional_chapter` row exists AND
     * [regionalChapterEnforcementConfig] is enabled (see that class's own KDoc "Review-fix
     * reasoning" for why the default is off); must stay `null` when no chapter exists at all yet
     * (rejecting a non-null id in that case rather than silently ignoring it -- same "reject
     * malformed input, never silently drop it" posture this codebase applies elsewhere). An
     * unknown/malformed id is rejected without distinguishing the two (same "no information about
     * WHICH check failed beyond the type" posture [MemberEmailInUseException]'s own KDoc
     * documents for other validation paths in this codebase).
     */
    private fun requireValidRegionalChapterSelection(regionalChapterId: String?): Uuid? {
        val anyChapterExists = RegionalChapterTable.selectAll().count() > 0
        if (!anyChapterExists) {
            if (regionalChapterId != null) throw BadRequestException("No regional chapters exist yet -- regionalChapterId must be null")
            return null
        }
        if (regionalChapterId == null) {
            if (regionalChapterEnforcementConfig.enabled) throw RegionalChapterRequiredException()
            return null
        }
        val id =
            runCatching {
                Uuid.parse(
                    regionalChapterId,
                )
            }.getOrElse { throw BadRequestException("regionalChapterId is not a valid id") }
        val exists = RegionalChapterTable.selectAll().where { RegionalChapterTable.id eq id }.count() > 0
        if (!exists) throw BadRequestException("Unknown regionalChapterId")
        return id
    }
}
