package network.lapis.cloud.shared.domain

import dev.kilua.rpc.types.Decimal
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

/**
 * The issuing association's own letterhead (V0.4.1 Serienbrief/PDF engine) -- name/address for
 * every letter template, bank details ([bankIban]/[bankBic]) for a Beitragsrechnung's payment
 * instructions, and the Gemeinnuetzigkeit tax-exemption reference ([taxExemptionAuthority]/
 * [taxExemptionDate] -- the issuing Finanzamt and date of the Freistellungsbescheid) required for
 * a legally complete Spendenbescheinigung.
 *
 * Exactly one row exists in this codebase, enforced by convention only (see
 * `network.lapis.cloud.server.db.generated.OrganizationSettingsTable` KDoc and
 * `lapis-server/src/main/kuml/11-organization-settings.kuml.kts` file header) -- there is no
 * create/delete RPC, only [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.getOrganizationSettings]/
 * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateOrganizationSettings], both
 * always targeting that single seeded row. Every field except [id]/[name] is nullable -- a fresh
 * deployment is seeded with a placeholder [name] only, an ADMIN must configure the rest before a
 * legally complete Spendenbescheinigung/Beitragsrechnung can be generated (see
 * `network.lapis.cloud.server.routes.registerMailmergeRoutes` KDoc for the completeness guards
 * this enforces at generation time).
 *
 * [isPoliticalParty] (V0.4.1 fix wave) selects the Spendenbescheinigung's legal basis --
 * `false` (default, gemeinnuetziger Verein, § 10b EStG deduction) or `true` (political party,
 * § 34g EStG tax credit) -- see `network.lapis.cloud.server.pdf.SpendenbescheinigungPdfGenerator`
 * KDoc for why this branch exists and what remains an unverified simplification.
 *
 * [postalMailEnabled] (V0.4.2 Letterxpress postal-mail dispatch) is the explicit opt-in gate for
 * the whole postal-dispatch feature -- **defaults to `false`/off**. Postal dispatch sends a
 * member's postal address (PII) to Letterxpress, a third-party data processor: enabling this in
 * real operation requires the association/party to have a Data Processing Agreement
 * (Auftragsverarbeitungsvertrag/AVV) with Letterxpress **in place first** -- an organizational/
 * legal precondition this codebase cannot verify or enforce. ADMIN-only to set (same tier as every
 * other field, via [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateOrganizationSettings]).
 * See `network.lapis.cloud.server.rpc.PostalMailService` KDoc for the runtime gate this backs.
 *
 * [politicianRankingEnabled] (V0.6.4 Politiker-Profile und Politiker-Ranking) is the explicit
 * opt-in gate for the whole feature -- **defaults to `false`/off**, same "independent flag, not
 * folded into [isPoliticalParty]" reasoning [postalMailEnabled] already established. ADMIN-only to
 * set, same tier as every other field. See `network.lapis.cloud.server.rpc.PoliticianService`
 * KDoc for the runtime gate this backs.
 *
 * [auctionEnabled]/[auctionMaxValueLtr] (V0.6.2 LTR-Auktion) are **READ-ONLY here** -- unlike
 * every field above, they are deliberately absent from [OrganizationSettingsInput] and can NEVER
 * be changed via [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateOrganizationSettings].
 * [auctionEnabled] defaults to `false`/off and can only be flipped on via the auditable
 * disclaimer-acknowledgment flow
 * [network.lapis.cloud.shared.rpc.IAuctionService.enableAuction]/off via
 * [network.lapis.cloud.shared.rpc.IAuctionService.disableAuction] -- stronger than
 * [postalMailEnabled]/[politicianRankingEnabled]'s own opt-in gates, which the generic update path
 * CAN flip. [auctionMaxValueLtr] (nullable, default `null` = no cap) is set via
 * [network.lapis.cloud.shared.rpc.IAuctionService.setAuctionMaxValueLtr]. The acknowledgment
 * history itself (who/when/which disclaimer version) is NOT duplicated here -- see
 * [network.lapis.cloud.shared.domain.AuctionSettingsDto] for that. See
 * `network.lapis.cloud.server.rpc.AuctionService`/`21-auction.kuml.kts` file header for the full
 * rationale.
 *
 * [sepaDebitEnabled]/[paymentGatewayEnabled] (Welle V1.2.1 "Zahlungs-Fundament") are **READ-ONLY
 * here**, same treatment as [auctionEnabled] -- absent from [OrganizationSettingsInput], settable
 * ONLY via [network.lapis.cloud.shared.rpc.ISepaService.enableSepaDebit]/`disableSepaDebit` and
 * [network.lapis.cloud.shared.rpc.IPaymentGatewayService.enablePaymentGateway]/`disablePaymentGateway`
 * (both disclaimer-acknowledgment-gated). [paymentGatewayProvider] is set together with
 * [paymentGatewayEnabled] by `enablePaymentGateway`, same read-only tier.
 *
 * [paymentBankAccountId]/[paymentFeeAccountId]/[contributionIncomeAccountId] (Welle V1.2.1) are
 * ordinary, ADMIN-writable configuration -- part of [OrganizationSettingsInput] like every field
 * above [sepaDebitEnabled] -- which SKR42 `LedgerAccount`s a manually marked-paid contribution
 * books into (see `network.lapis.cloud.server.rpc.ContributionPostingBridge` KDoc). Any `null`
 * degrades the bridge to a no-op (no journal entry, contribution status still transitions) rather
 * than throwing -- so a fresh/unconfigured organization's `markContributionPaid` behaves exactly as
 * it did before this wave.
 *
 * [dunningEnabled] (Welle V1.2.7 "Automatisiertes Mahnwesen") is **READ-ONLY here**, same treatment
 * as [sepaDebitEnabled] -- absent from [OrganizationSettingsInput], settable ONLY via
 * [network.lapis.cloud.shared.rpc.IDunningService.enableDunning] (disclaimer-acknowledgment)/
 * `disableDunning`.
 *
 * [donationIncomeAccountId] (Welle V1.2.8 "PSP-Checkout (Stripe)") is a fourth ordinary,
 * ADMIN-writable configuration field -- same treatment as [paymentBankAccountId]/
 * [paymentFeeAccountId]/[contributionIncomeAccountId] above, part of [OrganizationSettingsInput].
 * Which SKR42 `LedgerAccount` `network.lapis.cloud.server.rpc.DonationPostingBridge` books a gateway
 * donation's brutto amount into. `null` degrades the bridge to a no-op, same "unconfigured mapping"
 * treatment as the other three.
 *
 * [eventIncomeAccountId]/[eventIncomeSphere] (Welle V1.4.3.1 "Veranstaltungen") are a fifth
 * ordinary, ADMIN-writable configuration pair, same treatment as [donationIncomeAccountId] above --
 * part of [OrganizationSettingsInput]. Which SKR42 `LedgerAccount`
 * `network.lapis.cloud.server.rpc.EventFeePostingBridge` books a confirmed participation-fee
 * payment's brutto amount into, and under which of the four §§51-68 AO Gemeinnuetzigkeit spheres
 * (default [GemeinnuetzigkeitSphere.ZWECKBETRIEB], mirroring `organization_settings
 * .event_income_sphere`'s own `DEFAULT` in `V18__events.sql`). `eventIncomeAccountId == null`
 * degrades the bridge to a no-op (a WARN-logged, unbooked payment_transaction), same "unconfigured
 * mapping" treatment as the other four -- **Review MAJOR fix**: these two columns existed in the
 * database since `V18__events.sql` but had no write path anywhere in this codebase before this fix
 * (`OrganizationSettingsInput` never carried them), so no ADMIN could ever configure them through
 * the application -- every confirmed event-fee payment was silently left unbooked.
 *
 * [datevBeraterNummer]/[datevMandantNummer] (Welle V1.4.5.2 "DATEV-Format-Export") are a sixth
 * ordinary, ADMIN-writable configuration pair, same tier as [eventIncomeAccountId] above -- part of
 * [OrganizationSettingsInput]. The Berater-/Mandantennummer the issuing Steuerberater assigns,
 * required by the DATEV-EXTF-Buchungsstapel header (fields 11/12) --
 * `network.lapis.cloud.server.accounting.datev.DatevBuchungsstapelWriter` refuses with a named
 * `BERATER_MANDANT_NOT_CONFIGURED` blocker while either is `null`, rather than emitting a file
 * DATEV would reject anyway.
 *
 * [travelExpenseAccountId] (Welle V1.4.11 "Reisekostenabrechnung") is a seventh ordinary,
 * ADMIN-writable configuration field -- same treatment as [eventIncomeAccountId] above, part of
 * [OrganizationSettingsInput]. Which SKR42 `LedgerAccount`
 * `network.lapis.cloud.server.rpc.TravelExpensePostingBridge` books an approved reimbursement's
 * EXPENSE-side debit into. `null` degrades the bridge to a no-op, same "unconfigured mapping"
 * treatment as the other six.
 *
 * [volunteerAllowanceAccountId] (Welle V1.4.12 "Übungsleiter- und Ehrenamtspauschale") is an
 * eighth ordinary, ADMIN-writable configuration field -- same treatment as [travelExpenseAccountId]
 * above, part of [OrganizationSettingsInput]. The second EXPENSE-typed mapping this codebase has.
 * Which SKR42 `LedgerAccount` `network.lapis.cloud.server.rpc.VolunteerAllowancePostingBridge`
 * books an approved allowance payment's EXPENSE-side debit into. `null` degrades the bridge to a
 * no-op, same "unconfigured mapping" treatment as the other seven.
 *
 * [vatEnabled] (Welle V1.4.13 "USt-Voranmeldung (Nachweishilfe)") is **READ-ONLY here**, same
 * treatment as [dunningEnabled] -- absent from [OrganizationSettingsInput], settable ONLY via
 * [network.lapis.cloud.shared.rpc.IVatService.enableVat] (disclaimer-acknowledgment)/`disableVat`.
 *
 * [isKleinunternehmer] (Welle V1.4.13) is a ninth ordinary, ADMIN-writable configuration field --
 * same treatment as [volunteerAllowanceAccountId] above, part of [OrganizationSettingsInput]. Only
 * has an observable effect while [vatEnabled] is `true` -- see
 * [network.lapis.cloud.shared.rpc.IAccountingService.getVatReturnPreview] KDoc. There is
 * deliberately NO automatic 25.000 €/100.000 € Kleinunternehmer-Schwellenwertueberwachung anywhere
 * in this codebase -- this field records a fact the organization/its Steuerberater has already
 * determined, it does not derive one.
 *
 * `travelMileageRatePerKm`/`travelPerDiemRate` (Welle V1.4.11) are DELIBERATELY ABSENT from both
 * this DTO and [OrganizationSettingsInput] -- unlike every field above, their read path is
 * [network.lapis.cloud.shared.rpc.ITravelExpenseService.getTravelExpenseRates] (every
 * authenticated member -- the self-service reimbursement form needs them, but
 * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.getOrganizationSettings] is
 * TREASURER/BOARD/ADMIN-gated) and their write path is
 * [network.lapis.cloud.shared.rpc.ITravelExpenseService.updateTravelExpenseRates] (ADMIN) -- the
 * same "settable/readable only through the owning service" tier [auctionEnabled]/
 * [sepaDebitEnabled] already establish above, here for the opposite reason (a narrower READ gate,
 * not a disclaimer-gated write). Since [network.lapis.cloud.shared.rpc.IOrganizationSettingsService
 * .updateOrganizationSettings] only ever writes the columns [OrganizationSettingsInput] actually
 * carries, keeping these two rates off that type makes an accidental overwrite through the generic
 * update path structurally impossible.
 *
 * [showPublicMemberCount] (Welle V1.9.10 "Mitgliederzahl-Sichtbarkeit") is a tenth ordinary,
 * ADMIN-writable configuration field -- same treatment as [isKleinunternehmer] above, part of
 * [OrganizationSettingsInput]. **Defaults to `true`** -- the only Boolean field in this whole DTO
 * whose default is `true` rather than `false`; every opt-in gate above ([postalMailEnabled],
 * [politicianRankingEnabled], [auctionEnabled], etc.) defaults to the conservative "off" state,
 * but this field is an opt-OUT: the pre-existing behaviour (active member count always shown on
 * the public landing page and `/transparenz`) must not change for any existing organization when
 * this field is introduced, so `true` is the safe default. Governs whether
 * `network.lapis.cloud.server.routes.PublicTransparencyReader.loadStats` includes the active member
 * count at all -- setting it to `false` hides the figure from both public pages within a few minutes
 * (subject to their existing response-cache TTLs), while leaving post counts and minted-LTR totals
 * unaffected.
 */
@Serializable
data class OrganizationSettingsDto(
    val id: String,
    val name: String,
    val street: String?,
    val postalCode: String?,
    val city: String?,
    val country: String?,
    val bankIban: String?,
    val bankBic: String?,
    val taxExemptionAuthority: String?,
    val taxExemptionDate: LocalDate?,
    val isPoliticalParty: Boolean = false,
    val postalMailEnabled: Boolean = false,
    val politicianRankingEnabled: Boolean = false,
    val auctionEnabled: Boolean = false,
    val auctionMaxValueLtr: Decimal? = null,
    val sepaDebitEnabled: Boolean = false,
    val paymentGatewayEnabled: Boolean = false,
    val paymentGatewayProvider: PaymentProvider? = null,
    val paymentBankAccountId: String? = null,
    val paymentFeeAccountId: String? = null,
    val contributionIncomeAccountId: String? = null,
    val dunningEnabled: Boolean = false,
    val donationIncomeAccountId: String? = null,
    val eventIncomeAccountId: String? = null,
    val eventIncomeSphere: GemeinnuetzigkeitSphere = GemeinnuetzigkeitSphere.ZWECKBETRIEB,
    val datevBeraterNummer: Int? = null,
    val datevMandantNummer: Int? = null,
    val travelExpenseAccountId: String? = null,
    val volunteerAllowanceAccountId: String? = null,
    val vatEnabled: Boolean = false,
    val isKleinunternehmer: Boolean = false,
    val receivablesAccountId: String? = null,
    val payablesAccountId: String? = null,
    val receivableDunningEnabled: Boolean = false,
    val showPublicMemberCount: Boolean = true,
    /**
     * V1.9.124 -- the instance default of the optional noise suppression in video conferences (the browser's own RNNoise filter, see
     * `docs/features/video-conferencing.adoc`). **Read-only here, like [sepaDebitEnabled]**: it is deliberately NOT in
     * [OrganizationSettingsInput]; it changes only through
     * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateNoiseSuppressionDefault] (ADMIN, audited). `false` = the filter is
     * off unless a person switches it on (the behaviour before V1.9.124).
     */
    val noiseSuppressionDefault: Boolean = false,
    /**
     * V1.9.129 -- whether members may lay logos, their name and a frame over their own camera image in video conferences. **Read-only
     * here**: it changes only through [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateVideoOverlaysOffered] (ADMIN,
     * audited). `false` = off (the behaviour before V1.9.129).
     */
    val videoOverlaysOffered: Boolean = false,
    /**
     * V1.9.143 -- instance switch of the optional pulpit recording in the encounter space (default off). **Read-only here**: it changes only
     * through [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updatePulpitRecordingEnabled] (ADMIN, audited).
     */
    val pulpitRecordingEnabled: Boolean = false,
    /** V1.9.143 -- the version of the operator notice the admin acknowledged when switching on; `null` until then. Read-only here. */
    val pulpitRecordingAcknowledgedNoticeVersion: String? = null,
    /** V1.9.143 -- whether the person at the pulpit has to confirm before a recording starts (default `true`). Read-only here. */
    val pulpitRecordingRequireConfirmation: Boolean = true,
    /** V1.9.143 -- `true` iff this server has a recording service at all (`LAPIS_RECORDING_ENABLED`); computed, never stored. */
    val pulpitRecordingInfrastructureAvailable: Boolean = false,
    /**
     * V1.9.144 -- instance switch of the optional member finder (default off). **Read-only here**: it changes only through
     * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateMemberFinderEnabled] (ADMIN, audited).
     */
    val memberFinderEnabled: Boolean = false,
    /** V1.9.144 -- the version of the operator notice the admin acknowledged when switching the finder on; `null` until then. Read-only here. */
    val memberFinderAcknowledgedNoticeVersion: String? = null,
    /**
     * V1.9.156 -- instance switch "recording and live streaming in event rooms" (default off). **Read-only here**: it changes only through
     * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateEventCaptureEnabled] (ADMIN, audited).
     */
    val eventCaptureEnabled: Boolean = false,
    /** V1.9.156 -- the version of the operator notice acknowledged when switching on; `null` until then. Read-only here. */
    val eventCaptureNoticeVersion: String? = null,
    /** V1.9.156 -- `true` while no `EVENT_REC` text was published (capture cannot be switched on then). Computed, never stored. */
    val eventCaptureTextIsPlaceholder: Boolean = true,
    /**
     * V1.9.201 -- the pre-selected bid visibility when a tender is created (default [TenderBidVisibility.HIDDEN_UNTIL_DEADLINE]). **Read-only
     * here**, deliberately NOT in [OrganizationSettingsInput]: it changes only through
     * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateTenderDefaultVisibility] (ADMIN, audited on change). It only pre-fills the form:
     * the visibility of a published tender never changes.
     */
    val tenderDefaultVisibility: TenderBidVisibility = TenderBidVisibility.HIDDEN_UNTIL_DEADLINE,
    /**
     * V1.9.255 -- `true` iff an ADMIN uploaded an own pause picture (otherwise the built-in default picture is used). **Read-only here**,
     * not in [OrganizationSettingsInput]: set only through `PauseMediaRoutes`.
     */
    val pauseImageCustom: Boolean = false,
    /** V1.9.255 -- cache-buster of the pause picture URL (first 8 characters of the stored key); `null` without an own picture. */
    val pauseImageVersion: String? = null,
    /** V1.9.255 -- display label of the pause music (sanitized file name); `null` without music. */
    val pauseMusicLabel: String? = null,
    /** V1.9.255 -- duration of the pause music in seconds; `null` without music. */
    val pauseMusicDurationSeconds: Int? = null,
    /** V1.9.255 -- cache-buster of the pause music URL; `null` without music. */
    val pauseMusicVersion: String? = null,
    /**
     * V1.9.262 -- organisation default of "Ansicht bei Aufzeichnung und Stream". Copied into a room only when the room is created; never
     * changes an existing room (only applyBroadcastViewDefaultToExistingRooms does). Read-only here, set via setConferenceBroadcastViewDefault.
     */
    val conferenceBroadcastViewDefault: ConferenceBroadcastView = ConferenceBroadcastView.RASTER,
    /**
     * V1.9.315 -- whether the online membership application ("Mitglied werden") is offered on this instance. **Read-only here**: it changes
     * only through [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateMembershipApplicationEnabled] (ADMIN, audited).
     * `true` = the behaviour before V1.9.315.
     */
    val membershipApplicationEnabled: Boolean = true,
    /**
     * V1.9.332 -- language code of the instance's single-language mails (one of de, en, es, fr, it, nl, pl, ru). **Read-only here**: it
     * changes only through [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateMailLanguage] (ADMIN, audited). `de` = the
     * behaviour before V1.9.332.
     */
    val mailLanguage: String = "de",
    /**
     * V1.9.344 -- whether the organisation allows the public texts of events to be sent to the operator's translation provider (instance switch
     * of the just-in-time translation). **Read-only here**: it changes only through
     * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateTranslationEnabled] (ADMIN, audited). `false` = the behaviour before V1.9.344.
     */
    val translationEnabled: Boolean = false,
    /** V1.9.344 -- whether the operator has configured a translation service at all (infrastructure fact, never stored; only shown to the admin). */
    val translationOperatorReady: Boolean = false,
    /**
     * V1.9.347 -- the separate switch for the translation of carpool notes. **Read-only here**: it changes only through
     * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateCarpoolTranslationEnabled] (ADMIN, audited). Effective only together with
     * [translationEnabled].
     */
    val carpoolTranslationEnabled: Boolean = false,
    /**
     * V1.9.348 (T5b) -- the separate switch for the translation of auction titles and descriptions. **Read-only here**: it changes only through
     * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateAuctionTranslationEnabled] (ADMIN, audited). Effective only together with
     * [translationEnabled].
     */
    val auctionTranslationEnabled: Boolean = false,
    /**
     * V1.9.357 -- the organisation's country code. **Read-only here** (no field in [OrganizationSettingsInput]: an input replaces everything
     * and a stale browser tab would clear it); changes only through `updateOrganizationCountryCode`.
     */
    val countryCode: String? = null,
    /**
     * V1.9.372 -- instance switch of the meeting series (Sitzungsreihen). **Read-only here**: changes only through
     * [network.lapis.cloud.shared.rpc.IOrganizationSettingsService.updateMeetingSeriesEnabled] (ADMIN, audited).
     */
    val meetingSeriesEnabled: Boolean = false,
    /** V1.9.379 -- the instance switch of the push notifications; changed only through `updatePushEnabled`. */
    val pushEnabled: Boolean = false,
    /** V1.9.380 -- the instance switch of the group chats; changed only through `updateGroupChatEnabled`. */
    val groupChatEnabled: Boolean = false,
    /** V1.9.396 -- e-mail/push notices about opened decisions; changed only through `updateDecisionNoticesEnabled`. */
    val decisionNoticesEnabled: Boolean = false,
    /** V1.9.396 -- reminders of meetings, events and shifts; changed only through `updateAppointmentRemindersEnabled`. */
    val appointmentRemindersEnabled: Boolean = false,
    /** V1.9.399: last day of the closed fiscal years. Read only; written by the fiscal-year close workflow. */
    val fiscalLockedThrough: LocalDate? = null,
    /** V1.9.400 -- annual collective donation receipts; changed only through `updateCollectiveReceiptsEnabled`. */
    val collectiveReceiptsEnabled: Boolean = false,
)

/** Replaces every field of the single [OrganizationSettingsDto] row wholesale (no partial update). */
@Serializable
data class OrganizationSettingsInput(
    val name: String,
    val street: String? = null,
    val postalCode: String? = null,
    val city: String? = null,
    val country: String? = null,
    val bankIban: String? = null,
    val bankBic: String? = null,
    val taxExemptionAuthority: String? = null,
    val taxExemptionDate: LocalDate? = null,
    val isPoliticalParty: Boolean = false,
    /** See [OrganizationSettingsDto.postalMailEnabled] KDoc -- AVV requirement applies here too. */
    val postalMailEnabled: Boolean = false,
    /** See [OrganizationSettingsDto.politicianRankingEnabled] KDoc. */
    val politicianRankingEnabled: Boolean = false,
    /** V1.2.1. See [OrganizationSettingsDto.paymentBankAccountId] KDoc. */
    val paymentBankAccountId: String? = null,
    /** V1.2.1. See [OrganizationSettingsDto.paymentFeeAccountId] KDoc. */
    val paymentFeeAccountId: String? = null,
    /** V1.2.1. See [OrganizationSettingsDto.contributionIncomeAccountId] KDoc. */
    val contributionIncomeAccountId: String? = null,
    /** V1.2.8. See [OrganizationSettingsDto.donationIncomeAccountId] KDoc. */
    val donationIncomeAccountId: String? = null,
    /** V1.4.3.1 (Review MAJOR fix). See [OrganizationSettingsDto.eventIncomeAccountId] KDoc. */
    val eventIncomeAccountId: String? = null,
    /** V1.4.3.1 (Review MAJOR fix). See [OrganizationSettingsDto.eventIncomeSphere] KDoc. */
    val eventIncomeSphere: GemeinnuetzigkeitSphere = GemeinnuetzigkeitSphere.ZWECKBETRIEB,
    /** V1.4.5.2. See [OrganizationSettingsDto.datevBeraterNummer] KDoc. */
    val datevBeraterNummer: Int? = null,
    /** V1.4.5.2. See [OrganizationSettingsDto.datevMandantNummer] KDoc. */
    val datevMandantNummer: Int? = null,
    /** V1.4.11. See [OrganizationSettingsDto.travelExpenseAccountId] KDoc. */
    val travelExpenseAccountId: String? = null,
    /** V1.4.12. See [OrganizationSettingsDto.volunteerAllowanceAccountId] KDoc. */
    val volunteerAllowanceAccountId: String? = null,
    /** V1.4.13. See [OrganizationSettingsDto.isKleinunternehmer] KDoc. `vatEnabled` is deliberately
     *  NOT a field here -- see that field's own KDoc, settable only via `IVatService`. */
    val isKleinunternehmer: Boolean = false,
    /** V1.4.15. See [OrganizationSettingsDto.receivablesAccountId] KDoc. */
    val receivablesAccountId: String? = null,
    /** V1.4.15. See [OrganizationSettingsDto.payablesAccountId] KDoc. */
    val payablesAccountId: String? = null,
    /** V1.4.15. Deliberately NOT disclaimer-gated (unlike `dunningEnabled`/`vatEnabled`) -- see
     *  `network.lapis.cloud.server.rpc.ReceivableDunningService` KDoc "drei Sicherungen" for why a
     *  plain ADMIN-writable opt-in flag is sufficient for this wave's scope (no PDF/postal
     *  dispatch). */
    val receivableDunningEnabled: Boolean = false,
    /** V1.9.10. See [OrganizationSettingsDto.showPublicMemberCount] KDoc. */
    val showPublicMemberCount: Boolean = true,
)
