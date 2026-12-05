package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.ConferenceGuestConsentAcknowledgmentInput
import network.lapis.cloud.shared.domain.EventCaptureAcknowledgmentInput
import network.lapis.cloud.shared.domain.EventCaptureStateDto
import network.lapis.cloud.shared.domain.EventCheckInResultDto
import network.lapis.cloud.shared.domain.EventCheckInRosterDto
import network.lapis.cloud.shared.domain.EventDto
import network.lapis.cloud.shared.domain.EventEncounterSpaceOptionDto
import network.lapis.cloud.shared.domain.EventGuestParticipantDto
import network.lapis.cloud.shared.domain.EventInput
import network.lapis.cloud.shared.domain.EventInvoiceRequestDto
import network.lapis.cloud.shared.domain.EventOnlineJoinResultDto
import network.lapis.cloud.shared.domain.EventOnlineOutcome
import network.lapis.cloud.shared.domain.EventPageDto
import network.lapis.cloud.shared.domain.EventQuery
import network.lapis.cloud.shared.domain.EventRefundDto
import network.lapis.cloud.shared.domain.EventRegistrationDto
import network.lapis.cloud.shared.domain.EventRegistrationResultDto
import network.lapis.cloud.shared.domain.EventSeriesCreateResultDto
import network.lapis.cloud.shared.domain.EventSeriesEditResultDto
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.domain.EventSeriesImpactDto
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.SeriesExtensionInput
import network.lapis.cloud.shared.domain.SeriesExtensionPreviewDto
import network.lapis.cloud.shared.domain.SeriesPreviewDto

/**
 * Welle V1.4.3.1 "Veranstaltungen: Kernschleife + Anmeldegebuehren-Zahlung" -- the AUTHENTICATED
 * RPC surface. The unauthenticated public registration path
 * (`network.lapis.cloud.server.routes.registerEventPublicRoutes`, a classic server-rendered
 * `<form>`) does not go through this interface at all -- see that file's own KDoc.
 *
 * **No amount parameter anywhere in this interface, deliberately** -- [registerSelf] always reads
 * the fee exclusively from `event.fee_amount`, server-side, under the event row lock
 * (`EventCapacityGuard.withEventLock`). This is a structural (not merely validated) guarantee: a
 * caller cannot even attempt to pass a different amount.
 */
@RpcService
interface IEventService {
    /** Role: any authenticated member. `MEMBERS_ONLY`-visibility events are included; `PUBLIC` ones too (a member sees at least what a stranger sees). [limit] is server-capped. */
    suspend fun listEvents(query: EventQuery = EventQuery()): EventPageDto

    /** Role: any authenticated member. */
    suspend fun getEvent(id: String): EventDto

    /** Role: BOARD/ADMIN. Server validates [input] regardless of any client-side pre-check. */
    suspend fun createEvent(input: EventInput): EventDto

    /** Role: BOARD/ADMIN. `feeAmount`/`feeCurrency` are rejected if a non-CANCELLED/EXPIRED registration already exists -- see `EventDto.feeEditable`. */
    suspend fun updateEvent(
        id: String,
        input: EventInput,
    ): EventDto

    /** Role: BOARD/ADMIN. DRAFT -> PUBLISHED only; idempotent-by-rejection on an already-published/cancelled event. */
    suspend fun publishEvent(id: String): EventDto

    /** Role: BOARD/ADMIN. Cancels the event and mails every active (non-CANCELLED/EXPIRED) registrant. [reason] is included in that mail. */
    suspend fun cancelEvent(
        id: String,
        reason: String,
    ): EventDto

    /** Role: BOARD/ADMIN. Every registration, including CANCELLED/EXPIRED ones (for a full audit trail) -- NEVER exposed to a plain MEMBER (PII-leak boundary, see design-team plan). */
    suspend fun listRegistrations(eventId: String): List<EventRegistrationDto>

    /**
     * Role: any authenticated member. Self-registration for the calling member. The fee amount is
     * NEVER client-supplied -- see interface KDoc. Returns a [EventRegistrationResultDto] whose
     * `checkoutRedirectUrl` is set iff the event's fee is `> 0` and a seat (not a waitlist slot) was
     * granted.
     */
    suspend fun registerSelf(eventId: String): EventRegistrationResultDto

    /**
     * V1.9.204 -- like [registerSelf], plus an optional [message] to the organisers (at most
     * [network.lapis.cloud.shared.domain.EventRegistrationMessageLimits.MAX_LENGTH] characters; longer is a BadRequest). The message is
     * stored with the registration, never changed afterwards, and visible only to BOARD/ADMIN via [getRegistrationOverview].
     */
    suspend fun registerSelfWithMessage(
        eventId: String,
        message: String?,
    ): EventRegistrationResultDto

    /**
     * V1.9.204 -- BOARD/ADMIN. Counters plus every registration of [eventId] (capped, see `truncated`), with the registrant message and
     * payment state. The only call that returns a message.
     */
    suspend fun getRegistrationOverview(eventId: String): network.lapis.cloud.shared.domain.EventRegistrationOverviewDto

    /** Role: any authenticated member. Cancels the CALLING member's own registration for [eventId] -- never someone else's. */
    suspend fun cancelOwnRegistration(eventId: String): EventRegistrationDto

    /**
     * Role: BOARD/ADMIN. Manual fallback sweep (expire stale holds, promote the waitlist head) --
     * this codebase has no scheduler/background-job infrastructure, so every OTHER sweep trigger is
     * lazy (inside `EventCapacityGuard.withEventLock`, or the `checkout.session.expired` webhook).
     * This is the human-operated safety net for an event nobody happens to touch otherwise.
     */
    suspend fun sweepEvent(id: String): EventDto

    /**
     * Welle V1.4.3.2 "Veranstaltungen: Ticketing/QR-Codes". Role: BOARD/ADMIN. Opens the door: issues
     * a ticket, idempotently, for every CONFIRMED registration on [eventId] that does not have one
     * yet (a V1.4.3.1-era registration, or the result of a later re-open) and returns the resulting
     * guest list. Safe to call repeatedly (e.g. every time the check-in screen is opened) -- a second
     * call is a no-op for any row that already has a ticket.
     */
    suspend fun openCheckIn(eventId: String): EventCheckInRosterDto

    /**
     * Role: BOARD/ADMIN. Looks [code] up (globally, not scoped to [eventId] -- see
     * [network.lapis.cloud.server.events.EventCheckIn] KDoc for why) and, if it resolves to a
     * CONFIRMED, not-yet-checked-in registration on THIS event, marks it checked in. Never throws
     * for a fachlich outcome -- see [EventCheckInResultDto]/`EventCheckInOutcome`.
     */
    suspend fun checkInByCode(
        eventId: String,
        code: String,
    ): EventCheckInResultDto

    /**
     * Role: BOARD/ADMIN. The list-based counterpart of [checkInByCode] -- for a guest without a
     * phone/printed code, checked in straight off the roster. [eventId] is the SAME "which
     * check-in screen is this call coming from" binding [checkInByCode] gets from its own
     * parameter -- without it, this call has no way to enforce the check-in screen's own event
     * scope, and [network.lapis.cloud.server.events.EventCheckIn]'s WRONG_EVENT guard becomes a
     * tautology on this path (fix, review MINOR: see that class's KDoc "verbindliche Reihenfolge"
     * step 4).
     */
    suspend fun checkInRegistration(
        eventId: String,
        registrationId: String,
    ): EventCheckInResultDto

    /**
     * Role: BOARD/ADMIN. Rotates [registrationId]'s ticket code (the previously issued one stops
     * working) and mails the new ticket link to the registrant. A recovery path, not the normal
     * route -- see `network.lapis.cloud.server.events.EventTicketIssuer.reissue` KDoc.
     */
    suspend fun reissueTicket(registrationId: String)

    /**
     * Welle V1.4.3.6 "Externe Rechnungsstellung für Veranstaltungen". Role: TREASURER/ADMIN. The
     * small orchestrating bridge "Admin stellt Rechnung statt Stripe-Zahlung": books
     * [EventInvoiceRequestDto.registrationId]'s frozen `feeAmount` as a new RECEIVABLE via the
     * EXISTING `OpenItemService`/`OpenItemPostingBridge` debtor bookkeeping (Welle V1.4.15) --
     * NO new booking logic. Only permitted for a CONFIRMED registration that does not already have
     * an open item (`EventRegistrationDto.openItemId == null`) and whose `feeAmount > 0`. Every
     * billing-address field is optional; when present, each is server-length-validated against the
     * `event_registration.billing_*` `VARCHAR` widths. [EventInvoiceRequestDto.dueInDays] must be
     * `> 0` and becomes the resulting `OpenItem.dueDate` (itemDate = today).
     */
    suspend fun issueEventInvoice(input: EventInvoiceRequestDto): EventRegistrationDto

    /**
     * Dritte und letzte Folgewelle "Wiederkehrende Veranstaltungen". Role: BOARD/ADMIN. Live-
     * Vorschau -- validates [rule] against [startsAt] the same way [createEventSeries] itself will
     * (server re-validates, NEVER trusts a client-supplied raw RRULE string) and returns the
     * expansion's count/first/last plus a ready-to-display sentence (`SeriesPreviewDto.sentence`).
     * Rate-limited separately (higher budget than the other event-management RPCs -- called on
     * every keystroke/selection change, client-debounced but not server-trusted to enforce that).
     */
    suspend fun previewSeries(
        startsAt: LocalDateTime,
        endsAt: LocalDateTime,
        rule: RecurrenceRuleInput,
    ): SeriesPreviewDto

    /**
     * Role: BOARD/ADMIN. Materializes a whole series from [input] (the shared template -- see
     * `EventSeriesMaterializer` KDoc "Serie-Vorlage") and [rule]. Every instance is created
     * `PUBLISHED` immediately (Entscheidung F3). Server re-validates [rule] against `input.startsAt`
     * regardless of any prior `previewSeries` call.
     */
    suspend fun createEventSeries(
        input: EventInput,
        rule: RecurrenceRuleInput,
    ): EventSeriesCreateResultDto

    /**
     * Role: BOARD/ADMIN. The numbers under the edit dialog's THIS/FOLLOWING/ALL radiobuttons --
     * called once per scope choice (or up to three times in parallel when the dialog opens), never
     * trusted as authoritative by [updateSeriesEvent]/[cancelSeriesEvent] (those recompute the
     * impact themselves, TOCTOU-safe, under the row lock).
     */
    suspend fun impactOfSeriesEdit(
        eventId: String,
        scope: EventSeriesEditScope,
    ): EventSeriesImpactDto

    /**
     * Role: BOARD/ADMIN. Applies [input] to [eventId]'s series under [scope] -- see
     * `EventSeriesEditScope` KDoc for what each scope means, and `EventSeriesMaterializer.applyEdit`
     * for the write path (row-lock discipline, FOLLOWING-split handling).
     */
    suspend fun updateSeriesEvent(
        eventId: String,
        input: EventInput,
        scope: EventSeriesEditScope,
    ): EventSeriesEditResultDto

    /**
     * Role: BOARD/ADMIN. Deletes or cancels [eventId]'s series under [scope] -- an instance with no
     * registrations of any status is hard-deleted, one with any is cancelled and its active
     * registrants are mailed [reason] (same mail as [cancelEvent], per affected instance). See
     * `EventSeriesMaterializer.deleteOrCancel` KDoc "Entscheidung 3".
     */
    suspend fun cancelSeriesEvent(
        eventId: String,
        scope: EventSeriesEditScope,
        reason: String,
    ): EventSeriesEditResultDto

    /**
     * V1.9.35 -- BOARD/ADMIN. Paid registrations that are CANCELLED/EXPIRED and not yet marked
     * refunded, oldest first, max 200.
     */
    suspend fun listOpenEventRefunds(): List<EventRefundDto>

    /**
     * V1.9.35 -- BOARD/ADMIN. Records that a refund was paid OUTSIDE Lapis Cloud. Moves no money,
     * posts no booking. [ConflictException] if the registration is not (or no longer) open.
     */
    suspend fun markEventRefunded(registrationId: String): EventRefundDto

    /**
     * V1.9.35 -- the caller's OWN `PENDING_PAYMENT` registration of [eventId]: start or reuse the
     * checkout. The amount comes from the server only. Every non-success is one [ConflictException].
     */
    suspend fun resumeOwnEventPayment(eventId: String): EventRegistrationResultDto

    /**
     * V1.9.113 -- take part online in [eventId]. Every refusal of an unknown, hidden, cancelled or unauthorized event is the identical
     * [EventOnlineOutcome.FORBIDDEN]. For a Lapis conference the room is created on the FIRST successful call (exactly once, also under
     * concurrent first joins); the returned token always comes from the room's server-side authorization re-check. [guestConsent] is
     * required (and checked against `EventGuestNotice`) only for a GUEST/FRIEND account; ignored for a member.
     */
    suspend fun joinEventOnline(
        eventId: String,
        guestConsent: ConferenceGuestConsentAcknowledgmentInput?,
    ): EventOnlineJoinResultDto

    /** V1.9.113 -- moderator only (organizer, BOARD/ADMIN): the account-less participants currently in the event conference (read from LiveKit). */
    suspend fun listEventGuests(eventId: String): List<EventGuestParticipantDto>

    /** V1.9.113 -- moderator only: removes one account-less participant. [identity] must start with `evg-`, otherwise [BadRequestException]. */
    suspend fun removeEventGuest(
        eventId: String,
        identity: String,
    )

    /** V1.9.113 -- BOARD/ADMIN: all active, non-archived encounter spaces for the event form's picker. */
    suspend fun listEncounterSpacesForEvents(): List<EventEncounterSpaceOptionDto>

    /**
     * V1.9.156 -- the capture state of [eventId] (release, lock reason, the consent text a participant must acknowledge). Everybody who may
     * see the event; an unknown or hidden event is the same refusal as [getEvent].
     */
    suspend fun getEventCaptureState(eventId: String): EventCaptureStateDto

    /**
     * V1.9.156 -- BOARD/ADMIN. Releases or withdraws the recording / live streaming of [eventId]'s online room. Only for a Lapis conference,
     * only while the instance switch is on. Since V1.9.280 switching it ON works at any time (also after the start: people inside are then asked in
     * the room); switching it OFF is refused only while a recording or stream runs ([network.lapis.cloud.shared.rpc.EventCaptureStillCapturingException]).
     */
    suspend fun setEventCaptureAllowed(
        eventId: String,
        allowed: Boolean,
    ): EventCaptureStateDto

    /**
     * V1.9.156 -- like [joinEventOnline], plus the capture consent. Required when the event allows recording or streaming
     * ([network.lapis.cloud.shared.rpc.EventCaptureNoticeRequiredException]); a stale text is
     * [network.lapis.cloud.shared.rpc.EventCaptureNoticeOutdatedException]. [guestConsent] carries the capture variant of the guest notice.
     */
    suspend fun joinEventOnlineWithCapture(
        eventId: String,
        guestConsent: ConferenceGuestConsentAcknowledgmentInput?,
        captureConsent: EventCaptureAcknowledgmentInput?,
    ): EventOnlineJoinResultDto

    /**
     * V1.9.280 -- a member (or a guest with an account) who is INSIDE the event room acknowledges the current capture consent after the release was
     * switched on. Needs an open participation in the event room; a stale text is [network.lapis.cloud.shared.rpc.EventCaptureNoticeOutdatedException].
     * Declining has no server call: the client simply leaves the room.
     */
    suspend fun acknowledgeEventCaptureInRoom(
        eventId: String,
        consent: EventCaptureAcknowledgmentInput,
    ): EventCaptureStateDto

    /**
     * V1.9.344. Whether the author may switch on the automatic translation of an event (the consent box is only offered then): the caller must be
     * BOARD/ADMIN, the operator must have configured a translation service and the organisation must have switched it on. Never throws for a
     * missing right (answers `false`).
     */
    suspend fun translationAvailable(): Boolean

    /**
     * V1.9.356 -- BOARD/ADMIN. [setEventCaptureAllowed] for a series scope (THIS also for an individually changed occurrence). FOLLOWING / ALL
     * skip changed, cancelled and finished occurrences; a running recording or an event without a Lapis conference is reported per date.
     */
    suspend fun setSeriesCaptureAllowed(
        eventId: String,
        scope: EventSeriesEditScope,
        allowed: Boolean,
    ): EventSeriesEditResultDto

    /** V1.9.356 -- BOARD/ADMIN. What an extension of the series of [eventId] would create. */
    suspend fun previewSeriesExtension(
        eventId: String,
        input: SeriesExtensionInput,
    ): SeriesExtensionPreviewDto

    /** V1.9.356 -- BOARD/ADMIN. Extends the series; [previewToken] must still match the series (otherwise a conflict). */
    suspend fun extendSeries(
        eventId: String,
        input: SeriesExtensionInput,
        previewToken: String,
    ): EventSeriesEditResultDto
}
