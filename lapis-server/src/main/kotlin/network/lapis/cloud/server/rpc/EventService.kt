package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.plus
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.ConferenceRoomTable
import network.lapis.cloud.server.db.generated.EncounterSpaceTable
import network.lapis.cloud.server.db.generated.EventRegistrationTable
import network.lapis.cloud.server.db.generated.EventSeriesTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.db.generated.OpenItemTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.events.EVENT_ROOM_UNSUPPORTED
import network.lapis.cloud.server.events.EventCapacityGuard
import network.lapis.cloud.server.events.EventCaptureAcknowledgments
import network.lapis.cloud.server.events.EventCaptureDefaults
import network.lapis.cloud.server.events.EventCaptureLiveBroadcaster
import network.lapis.cloud.server.events.EventCaptureLock
import network.lapis.cloud.server.events.EventCaptureRequirement
import network.lapis.cloud.server.events.EventCheckIn
import network.lapis.cloud.server.events.EventCoverPolicy
import network.lapis.cloud.server.events.EventMemberVisibility
import network.lapis.cloud.server.events.EventOnlineJoin
import network.lapis.cloud.server.events.EventOnlineLifecycle
import network.lapis.cloud.server.events.EventOnlineServices
import network.lapis.cloud.server.events.EventOnlineWindow
import network.lapis.cloud.server.events.EventPolicy
import network.lapis.cloud.server.events.EventRefunds
import network.lapis.cloud.server.events.EventRegistrationMessage
import network.lapis.cloud.server.events.EventRegistrationMessageNotifier
import network.lapis.cloud.server.events.EventRegistrationResult
import network.lapis.cloud.server.events.EventRegistrationSubmission
import network.lapis.cloud.server.events.EventRegistrationView
import network.lapis.cloud.server.events.EventRoomCollisionGuard
import network.lapis.cloud.server.events.EventRoomStore
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.server.events.EventTicketIssuer
import network.lapis.cloud.server.events.EventTicketPolicy
import network.lapis.cloud.server.events.MemberEventSelfRegistration
import network.lapis.cloud.server.events.mailPromotion
import network.lapis.cloud.server.events.series.EventSeriesExtension
import network.lapis.cloud.server.events.series.EventSeriesLimits
import network.lapis.cloud.server.events.series.EventSeriesLineage
import network.lapis.cloud.server.events.series.EventSeriesMaterializer
import network.lapis.cloud.server.events.series.EventSeriesScopeClassifier
import network.lapis.cloud.server.events.series.EventSeriesScopeEngine
import network.lapis.cloud.server.events.series.RecurrenceExpander
import network.lapis.cloud.server.events.series.RecurrenceRuleBuilder
import network.lapis.cloud.server.events.series.RecurrenceSentence
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.meetingevent.MeetingEventLinkAudit
import network.lapis.cloud.server.governance.meetingevent.MeetingEventLinkOperations
import network.lapis.cloud.server.governance.meetingevent.MeetingEventLinkStore
import network.lapis.cloud.server.governance.meetingevent.MeetingEventOfficerAccess
import network.lapis.cloud.server.mail.EventMailTemplates
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.MailLanguage
import network.lapis.cloud.server.mail.outbox.OutboundMail
import network.lapis.cloud.server.payment.psp.PspCheckoutGateway
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.MeetingEventGrant
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.server.time.ServerClock
import network.lapis.cloud.server.translation.EventTranslationConsent
import network.lapis.cloud.server.translation.OrganizationTranslationSwitch
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.AuditMarkers
import network.lapis.cloud.shared.domain.ConferenceGuestConsentAcknowledgmentInput
import network.lapis.cloud.shared.domain.CounterpartyKey
import network.lapis.cloud.shared.domain.EventCaptureAcknowledgmentInput
import network.lapis.cloud.shared.domain.EventCaptureChangeLock
import network.lapis.cloud.shared.domain.EventCaptureStateDto
import network.lapis.cloud.shared.domain.EventCheckInResultDto
import network.lapis.cloud.shared.domain.EventCheckInRosterDto
import network.lapis.cloud.shared.domain.EventCheckInRowDto
import network.lapis.cloud.shared.domain.EventDto
import network.lapis.cloud.shared.domain.EventEncounterSpaceOptionDto
import network.lapis.cloud.shared.domain.EventGuestParticipantDto
import network.lapis.cloud.shared.domain.EventInput
import network.lapis.cloud.shared.domain.EventInvoiceRequestDto
import network.lapis.cloud.shared.domain.EventManageScope
import network.lapis.cloud.shared.domain.EventOnlineJoinResultDto
import network.lapis.cloud.shared.domain.EventOnlineKind
import network.lapis.cloud.shared.domain.EventOnlineOutcome
import network.lapis.cloud.shared.domain.EventPageDto
import network.lapis.cloud.shared.domain.EventQuery
import network.lapis.cloud.shared.domain.EventRefundDto
import network.lapis.cloud.shared.domain.EventRegistrationDto
import network.lapis.cloud.shared.domain.EventRegistrationOverviewDto
import network.lapis.cloud.shared.domain.EventRegistrationResultDto
import network.lapis.cloud.shared.domain.EventRegistrationStatus
import network.lapis.cloud.shared.domain.EventRegistrationStatusSets
import network.lapis.cloud.shared.domain.EventSeriesCreateResultDto
import network.lapis.cloud.shared.domain.EventSeriesEditResultDto
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.domain.EventSeriesImpactDto
import network.lapis.cloud.shared.domain.EventStatus
import network.lapis.cloud.shared.domain.EventVisibility
import network.lapis.cloud.shared.domain.MeetingEventLinkAuditKind
import network.lapis.cloud.shared.domain.OpenItemDirection
import network.lapis.cloud.shared.domain.OpenItemSnapshot
import network.lapis.cloud.shared.domain.OpenItemStatus
import network.lapis.cloud.shared.domain.PaymentProvider
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.SeriesExtensionInput
import network.lapis.cloud.shared.domain.SeriesExtensionMode
import network.lapis.cloud.shared.domain.SeriesExtensionPreviewDto
import network.lapis.cloud.shared.domain.SeriesPreviewDto
import network.lapis.cloud.shared.domain.SeriesSkipReason
import network.lapis.cloud.shared.domain.SeriesSkippedOccurrenceDto
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.EventCaptureChangeLockedException
import network.lapis.cloud.shared.rpc.EventCaptureStillCapturingException
import network.lapis.cloud.shared.rpc.EventNotLinkableException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IEventService
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.ServiceBusyException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import java.time.ZoneId
import kotlin.uuid.Uuid

private val logger =
    io.github.oshai.kotlinlogging.KotlinLogging
        .logger {}

private val EVENT_MANAGE_ROLES = arrayOf(AccountRole.BOARD, AccountRole.ADMIN)
private val EVENT_INVOICE_ROLES = arrayOf(AccountRole.TREASURER, AccountRole.ADMIN)

/** Matches `billing_street VARCHAR(200)` in V38__event_invoice.sql. */
private const val MAX_BILLING_STREET_LENGTH = 200

/** Matches `billing_postal_code VARCHAR(20)` in V38__event_invoice.sql. */
private const val MAX_BILLING_POSTAL_CODE_LENGTH = 20

/** Matches `billing_city VARCHAR(200)` in V38__event_invoice.sql. */
private const val MAX_BILLING_CITY_LENGTH = 200

/** Matches `billing_country VARCHAR(100)` in V38__event_invoice.sql. */
private const val MAX_BILLING_COUNTRY_LENGTH = 100

/**
 * Bounded retry count for `EventService.computeSeriesImpact`'s snapshot-plan-lock-recheck loop --
 * see that function's KDoc. A concurrent repoint/detach has to land in the narrow window between
 * the unlocked snapshot and the ascending-UUID lock pass to force a retry at all; a handful of
 * attempts is far more than that race could plausibly need in practice, and a bound (instead of an
 * unconditional loop) turns a pathological hot-contention case into a clear `ConflictException`
 * for the caller to retry, rather than a request that spins forever.
 */
private const val MAX_SERIES_IMPACT_LOCK_ATTEMPTS = 5

/** V1.9.113 -- DoS cap of the encounter-space picker of the event form. */
private const val MAX_ENCOUNTER_SPACE_OPTIONS = 200

private fun requireMaxLength(
    value: String?,
    max: Int,
    fieldName: String,
) {
    if (value != null && value.length > max) {
        throw BadRequestException("$fieldName must be at most $max characters")
    }
}

/**
 * Welle V1.4.3.1 "Veranstaltungen: Kernschleife + Anmeldegebuehren-Zahlung" -- the authenticated RPC
 * surface. See [IEventService] KDoc for the role split, and
 * `network.lapis.cloud.server.events.EventRegistrationSubmission` for the shared registration
 * fachlogik this class delegates the actual member self-registration to.
 *
 * A plain `MEMBER` sees only `PUBLISHED` events via [listEvents]/[getEvent] -- `DRAFT`/`CANCELLED`
 * events are BOARD/ADMIN-only, same information-hiding posture the rest of this codebase applies to
 * not-yet-public content.
 */
class EventService(
    private val call: ApplicationCall,
    private val checkoutGateways: Map<PaymentProvider, PspCheckoutGateway>,
    private val baseUrl: String,
    private val mailDispatcher: MailDispatcher,
    private val writeRateLimiter: FederationInboxRateLimiter,
    // Welle V1.4.3.2 -- deliberately SEPARATE from [writeRateLimiter]: a door check-in can produce
    // hundreds of scans in a few minutes, which writeRateLimiter's 60/min budget (tuned for ordinary
    // BOARD/ADMIN event-management clicks) would throttle mid-event. See `IEventService.checkInByCode`
    // KDoc call sites' own rationale.
    private val checkInRateLimiter: FederationInboxRateLimiter,
    // Dritte Folgewelle "Wiederkehrende Veranstaltungen" -- deliberately SEPARATE from
    // [writeRateLimiter]: `previewSeries` is called on every keystroke/selection change in the
    // admin UI's recurrence editor (client-debounced to 400ms, never trusted server-side to
    // enforce that), a much higher-frequency budget than ordinary event-management writes.
    private val seriesPreviewRateLimiter: FederationInboxRateLimiter,
    // V1.9.113 "Online-Teilnahme" -- module-scoped bundle (provisioner, join coordinator, limiters); the default keeps every
    // pre-V1.9.113 construction working: with conferencing unconfigured every online action answers UNAVAILABLE.
    private val eventOnline: EventOnlineServices = EventOnlineServices.DISABLED,
    // V1.9.204 -- tells the event's creator about a registration with a message; the default (no-op) keeps older constructions working.
    private val messageNotifier: EventRegistrationMessageNotifier = EventRegistrationMessageNotifier.DISABLED,
    // V1.9.335 -- the instance mail language, read at SEND time; every event mail is single-language in it. Fails to `de`, never throws.
    private val mailLanguage: () -> String = { MailLanguage.instanceLanguage() },
    // V1.9.344 -- whether the operator configured a translation service at all (the organisation switch is read from the database).
    private val translationOperatorReady: Boolean = false,
    // V1.9.356 -- deletes a cover file no event refers to any more (after a series hard-delete); the default leaves it (older constructions).
    private val deleteCoverFile: (Uuid) -> Unit = {},
) : IEventService {
    private fun mailLang(): String = MailLanguage.instance(mailLanguage)

    /** Fixed, per [EventSeriesLimits.SUPPORTED_TIMEZONES] -- see that object's KDoc "Frage F2"/"Zeitzone" for why this codebase does not (yet) offer a per-series timezone picker. */
    private val seriesZone: ZoneId = ZoneId.of(EventSeriesLimits.SUPPORTED_TIMEZONES.first())

    private val submission by lazy {
        EventRegistrationSubmission(
            checkoutGateways = checkoutGateways,
            baseUrl = baseUrl,
            mailDispatcher = mailDispatcher,
            messageNotifier = messageNotifier,
            mailLanguage = mailLanguage,
        )
    }

    override suspend fun listEvents(query: EventQuery): EventPageDto {
        val current = resolveCurrentMember(call)
        val isManager = current.role in EVENT_MANAGE_ROLES
        val now = DbClock.nowLocalDateTime()
        val effectiveStatus = if (isManager) query.status else EventStatus.PUBLISHED
        return transaction {
            val (rows, total) =
                EventStore.list(
                    status = effectiveStatus,
                    includePast = query.includePast,
                    wallNow = OrganizationTimeZone.wallNowOf(now),
                    limit = query.limit,
                    offset = query.offset,
                    slug = query.slug,
                )
            val dtos =
                rows.map { row ->
                    row
                        .toEventDto(
                            now = now,
                            memberId = current.memberId,
                            baseUrl = baseUrl,
                        ).withLinkedMeeting(row = row, current = current, now = now)
                        .copy(manageScope = if (isManager) EventManageScope.FULL else EventManageScope.NONE)
                }
            EventPageDto(rows = dtos, totalCount = total, limit = query.limit.coerceIn(1, 200), offset = query.offset.coerceAtLeast(0))
        }
    }

    override suspend fun getEvent(id: String): EventDto {
        val current = resolveCurrentMember(call)
        val isManager = current.role in EVENT_MANAGE_ROLES
        val now = DbClock.nowLocalDateTime()
        return transaction {
            val row = EventStore.getEventOrThrow(id.toEventUuid())
            // V1.9.229: an officer of the announced Sitzung's committee reads (and manages) that event, DRAFT or not.
            val scope =
                when {
                    isManager -> EventManageScope.FULL
                    MeetingEventOfficerAccess.grantFor(current = current, eventRow = row) is MeetingEventGrant.Officer ->
                        EventManageScope.MEETING_OFFICER
                    else -> EventManageScope.NONE
                }
            if (scope == EventManageScope.NONE && !EventMemberVisibility.visibleWithoutManageScope(row[EventTable.status])) {
                throw NotFoundException("Event $id not found")
            }
            row
                .toEventDto(
                    now = now,
                    memberId = current.memberId,
                    baseUrl = baseUrl,
                ).withLinkedMeeting(row = row, current = current, now = now)
                .copy(manageScope = scope)
        }
    }

    override suspend fun createEvent(input: EventInput): EventDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        val now = DbClock.nowLocalDateTime()
        val normalized = EventPolicy.normalizedOnline(input)
        EventPolicy.validate(input = normalized, wallNow = OrganizationTimeZone.wallNowOf(now))
        requireLapisOnlineAvailable(kind = normalized.onlineKind)
        val roomId = normalized.roomId?.toEventUuid()
        return transaction {
            val encounterSpaceId = resolveEncounterSpace(input = normalized, existing = null)
            // Room-collision check, AFTER EventPolicy.validate, BEFORE the insert -- see
            // EventRoomCollisionGuard KDoc. No event-row lock exists yet to order against (this is
            // a brand-new event), so only the room row itself is locked here.
            if (roomId != null) {
                EventRoomCollisionGuard.assertNoOverlap(
                    roomId = roomId,
                    startsAt = normalized.startsAt,
                    endsAt = normalized.endsAt,
                    excludingEventId = null,
                )
            }
            // V1.9.344: refuse a consent the instance cannot honour BEFORE anything is written (the transaction would roll back anyway).
            if (normalized.translationConsent == true) requireTranslationAvailable()
            val id = Uuid.random()
            // V1.9.280: newly created events are released by default (instance switch on + Lapis conference); an explicit "no" wins.
            val captureAllowed = EventCaptureDefaults.resolve(explicit = normalized.captureAllowed, onlineKind = normalized.onlineKind)
            val slug =
                EventPolicy.slugFor(
                    title = normalized.title,
                ) { candidate -> EventStore.slugTaken(slug = candidate, excludingId = null) }
            EventStore.insertEvent(
                id = id,
                slug = slug,
                title = normalized.title.trim(),
                description = normalized.description.trim(),
                locationText = normalized.locationText?.trim()?.takeIf { it.isNotBlank() },
                onlineUrl = normalized.onlineUrl?.trim()?.takeIf { it.isNotBlank() },
                startsAt = normalized.startsAt,
                endsAt = normalized.endsAt,
                capacity = normalized.capacity,
                feeAmount = normalized.feeAmount,
                feeCurrency = normalized.feeCurrency,
                visibility = normalized.visibility,
                registrationClosesAt = normalized.registrationClosesAt,
                createdAt = now,
                createdBy = current.memberId,
                roomId = roomId,
                summary = EventPolicy.normalizedSummary(normalized.summary),
                coverImageAlt = EventPolicy.normalizedCoverImageAlt(normalized.coverImageAlt),
                onlineUrlPublic = normalized.onlineUrlPublic,
                onlineKind = normalized.onlineKind,
                encounterSpaceId = encounterSpaceId,
                captureAllowed = captureAllowed,
            )
            // V1.9.344: the consent is written BEFORE every audit record (AuditLogRecorder.record is the last lock-taking operation).
            applyTranslationConsent(
                current = current,
                eventId = id,
                existingConsent = false,
                wanted = normalized.translationConsent,
                now = now,
            )
            // V1.9.280: AuditLogRecorder.record is the LAST lock-taking operation of the transaction.
            if (captureAllowed) EventCaptureDefaults.auditCreated(eventId = id, actor = current, explicit = normalized.captureAllowed)
            EventStore.getEventOrThrow(id).toEventDto(now = now, memberId = current.memberId, baseUrl = baseUrl)
        }
    }

    override suspend fun updateEvent(
        id: String,
        input: EventInput,
    ): EventDto {
        val current = resolveCurrentMember(call)
        val isManager = current.role in EVENT_MANAGE_ROLES
        requireWithinRate(current.memberId)
        val now = DbClock.nowLocalDateTime()
        val eventId = id.toEventUuid()
        val normalized = EventPolicy.normalizedOnline(input)
        return transaction {
            if (isManager) {
                // Row lock, FIRST operation (Review MINOR fix, same discipline `cancelEvent` already
                // established): without it, a concurrent `EventRegistrationSubmission.submit`/
                // `registerSelf` holding `EventCapacityGuard.withEventLock`'s lock on this SAME row could
                // insert a fresh registration with the OLD fee between this transaction's un-locked
                // `hasNonInactiveRegistration` read below and its own commit -- letting the fee change
                // through even though a registration at the old fee now exists underneath it.
                val existing = EventStore.lockEventForUpdate(eventId) ?: throw NotFoundException("Event $eventId not found")
                val updated =
                    applyEventUpdate(current = current, eventId = eventId, existing = existing, normalized = normalized, now = now)
                updated
                    .toEventDto(
                        now = now,
                        memberId = current.memberId,
                        baseUrl = baseUrl,
                    ).withLinkedMeeting(row = updated, current = current, now = now)
                    .copy(manageScope = EventManageScope.FULL)
            } else {
                // V1.9.229: an officer of the Sitzung's committee edits the basics of THE event announcing it (allow-list, see the access object).
                val locked = MeetingEventOfficerAccess.lockForOfficer(current = current, eventId = eventId)
                val changed = MeetingEventOfficerAccess.checkOfficerUpdate(existing = locked.event, normalized = normalized)
                val updated =
                    applyEventUpdate(current = current, eventId = eventId, existing = locked.event, normalized = normalized, now = now)
                MeetingEventLinkAudit.record(
                    actor = current,
                    kind = MeetingEventLinkAuditKind.OFFICER_UPDATED,
                    meetingId = locked.grant.meetingId,
                    eventId = eventId,
                    changedFields = changed,
                    officerRole = locked.grant.officerRole,
                )
                updated
                    .toEventDto(
                        now = now,
                        memberId = current.memberId,
                        baseUrl = baseUrl,
                    ).withLinkedMeeting(row = updated, current = current, now = now)
                    .copy(manageScope = EventManageScope.MEETING_OFFICER)
            }
        }
    }

    override suspend fun translationAvailable(): Boolean {
        val current = resolveCurrentMember(call)
        if (current.role !in EVENT_MANAGE_ROLES) return false
        return translationOperatorReady && transaction { OrganizationTranslationSwitch.load() }
    }

    private fun requireTranslationAvailable() {
        if (!translationOperatorReady || !OrganizationTranslationSwitch.load()) {
            throw ConflictException("Die automatische Übersetzung ist auf dieser Instanz nicht eingeschaltet.")
        }
    }

    /**
     * V1.9.344 -- writes the author's translation consent (the ONLY writer is [EventTranslationConsent]). `null` or the stored value = nothing.
     * Granting needs the instance switch and an operator service (only the transition false -> true is checked: an unchanged `true` must not block
     * editing after the switch was turned off); revoking is always allowed and deletes the stored translations. A change is audited without any
     * event text. Runs in the caller's transaction, BEFORE any audit record of the same transaction.
     */
    private fun applyTranslationConsent(
        current: CurrentMember,
        eventId: Uuid,
        existingConsent: Boolean,
        wanted: Boolean?,
        now: LocalDateTime,
    ) {
        if (wanted == null || wanted == existingConsent) return
        if (wanted) requireTranslationAvailable()
        val changed = EventTranslationConsent.set(eventId = eventId, consent = wanted, actorId = current.memberId, now = now)
        if (changed) {
            AuditLogRecorder.record(
                actorMemberId = current.memberId,
                actorRole = current.role,
                entityType = AuditEntityType.EVENT,
                entityId = eventId,
                action = AuditAction.UPDATE,
                before = "{\"eventId\":\"$eventId\",\"translationConsent\":$existingConsent}",
                after = "{\"eventId\":\"$eventId\",\"translationConsent\":$wanted}",
            )
        }
    }

    /** The shared body of `updateEvent` (board AND officer path): [existing] is the event row, already locked by the caller. Returns the fresh row. */
    private fun applyEventUpdate(
        current: CurrentMember,
        eventId: Uuid,
        existing: ResultRow,
        normalized: EventInput,
        now: LocalDateTime,
    ): ResultRow {
        // Review MAJOR fix: `validate` used to run BEFORE this lock, with no way to tell "startsAt
        // genuinely moved into the past" apart from "startsAt already was, and still is, in the
        // past" -- see `EventPolicy.validate` KDoc. Passing the currently-stored `startsAt` here
        // (only obtainable once `existing` is loaded) makes that distinction possible.
        EventPolicy.validate(
            input = normalized,
            wallNow = OrganizationTimeZone.wallNowOf(now),
            existingStartsAt = existing[EventTable.startsAt],
        )
        // Switching an event TO a Lapis online kind needs conferencing on this server; an event that already has one may still be edited.
        if (normalized.onlineKind != existing[EventTable.onlineKind]) requireLapisOnlineAvailable(kind = normalized.onlineKind)
        val encounterSpaceId = resolveEncounterSpace(input = normalized, existing = existing)
        val hasActiveRegistrations = EventStore.hasNonInactiveRegistration(eventId)
        val feeChanged =
            normalized.feeAmount.compareTo(existing[EventTable.feeAmount]) != 0 ||
                normalized.feeCurrency != existing[EventTable.feeCurrency]
        if (hasActiveRegistrations && feeChanged) {
            throw ConflictException(
                "Die Teilnahmegebühr kann nicht mehr geändert werden -- es bestehen bereits Anmeldungen für diese Veranstaltung.",
            )
        }
        val roomId = normalized.roomId?.toEventUuid()
        // Room-collision check, AFTER EventPolicy.validate, BEFORE the update -- see
        // EventRoomCollisionGuard KDoc. The `event` row lock above is already held (this
        // function's very first operation) -- locking the room row here, AFTER it, follows the
        // same lock ordering every other multi-lock path in this class establishes (never
        // acquire a narrower-scoped lock before the wider one it nests inside).
        if (roomId != null) {
            EventRoomCollisionGuard.assertNoOverlap(
                roomId = roomId,
                startsAt = normalized.startsAt,
                endsAt = normalized.endsAt,
                excludingEventId = eventId,
            )
        }
        EventStore.updateEvent(
            id = eventId,
            title = normalized.title.trim(),
            description = normalized.description.trim(),
            locationText = normalized.locationText?.trim()?.takeIf { it.isNotBlank() },
            onlineUrl = normalized.onlineUrl?.trim()?.takeIf { it.isNotBlank() },
            startsAt = normalized.startsAt,
            endsAt = normalized.endsAt,
            capacity = normalized.capacity,
            feeAmount = if (feeChanged) normalized.feeAmount else null,
            feeCurrency = if (feeChanged) normalized.feeCurrency else null,
            visibility = normalized.visibility,
            registrationClosesAt = normalized.registrationClosesAt,
            roomId = roomId,
            summary = EventPolicy.normalizedSummary(normalized.summary),
            coverImageAlt = EventPolicy.normalizedCoverImageAlt(normalized.coverImageAlt),
            onlineUrlPublic = normalized.onlineUrlPublic,
            onlineKind = normalized.onlineKind,
            encounterSpaceId = encounterSpaceId,
        )
        // V1.9.113: keep the event's conference in step (veto while it runs, window follows a rescheduling).
        EventOnlineLifecycle.onEventSaved(
            eventId = eventId,
            kind = normalized.onlineKind,
            startsAt = normalized.startsAt,
            endsAt = normalized.endsAt,
            previousVisibility = existing[EventTable.visibility],
            newVisibility = normalized.visibility,
            previousRegistrationClosesAt = existing[EventTable.registrationClosesAt],
            newRegistrationClosesAt = normalized.registrationClosesAt,
        )
        // V1.9.344: the consent is written BEFORE every audit record (AuditLogRecorder.record is the last lock-taking operation).
        applyTranslationConsent(
            current = current,
            eventId = eventId,
            existingConsent = existing[EventTable.translationConsent],
            wanted = normalized.translationConsent,
            now = now,
        )
        // V1.9.156: switching an event away from a Lapis conference withdraws its capture release (EventOnlineLifecycle). The audit trail of the release
        // (EVENT_CAPTURE) must show that, like every other change of it. AuditLogRecorder.record is the LAST lock-taking operation of the transaction.
        val updated = EventStore.getEventOrThrow(eventId)
        if (existing[EventTable.captureAllowed] && !updated[EventTable.captureAllowed]) {
            AuditLogRecorder.record(
                actorMemberId = current.memberId,
                actorRole = current.role,
                entityType = AuditEntityType.EVENT_CAPTURE,
                entityId = eventId,
                action = AuditAction.UPDATE,
                before = "{\"eventId\":\"$eventId\",\"captureAllowed\":true}",
                after = "{\"eventId\":\"$eventId\",\"captureAllowed\":false}",
            )
        }
        return updated
    }

    override suspend fun publishEvent(id: String): EventDto {
        val current = resolveCurrentMember(call)
        val isManager = current.role in EVENT_MANAGE_ROLES
        requireWithinRate(current.memberId)
        val now = DbClock.nowLocalDateTime()
        val eventId = id.toEventUuid()
        return transaction {
            val grant: MeetingEventGrant.Officer?
            val existing: ResultRow
            if (isManager) {
                grant = null
                existing = EventStore.getEventOrThrow(eventId)
            } else {
                // V1.9.229: an officer publishes the DRAFT announcing their Sitzung -- to MEMBERS only (a public event stays with the board).
                val locked = MeetingEventOfficerAccess.lockForOfficer(current = current, eventId = eventId)
                grant = locked.grant
                existing = locked.event
            }
            if (existing[EventTable.status] != EventStatus.DRAFT) {
                throw ConflictException("Nur Veranstaltungen im Status Entwurf können veröffentlicht werden.")
            }
            if (grant != null) MeetingEventOfficerAccess.requireMembersOnly(existing)
            EventStore.setStatus(id = eventId, status = EventStatus.PUBLISHED, cancelledAt = null)
            if (grant != null) {
                MeetingEventLinkAudit.record(
                    actor = current,
                    kind = MeetingEventLinkAuditKind.OFFICER_PUBLISHED,
                    meetingId = grant.meetingId,
                    eventId = eventId,
                    officerRole = grant.officerRole,
                )
            }
            val published = EventStore.getEventOrThrow(eventId)
            published
                .toEventDto(
                    now = now,
                    memberId = current.memberId,
                    baseUrl = baseUrl,
                ).withLinkedMeeting(row = published, current = current, now = now)
                .copy(manageScope = if (grant == null) EventManageScope.FULL else EventManageScope.MEETING_OFFICER)
        }
    }

    override suspend fun cancelEvent(
        id: String,
        reason: String,
    ): EventDto {
        val current = resolveCurrentMember(call)
        val isManager = current.role in EVENT_MANAGE_ROLES
        requireWithinRate(current.memberId)
        if (reason.isBlank()) throw BadRequestException("Begründung ist erforderlich.")
        val now = DbClock.nowLocalDateTime()
        val eventId = id.toEventUuid()
        val (dto, notices) =
            transaction {
                if (isManager) {
                    val existing = EventStore.lockEventForUpdate(eventId) ?: throw NotFoundException("Event $eventId not found")
                    applyEventCancel(current = current, eventId = eventId, existing = existing, now = now, beforeLifecycle = {})
                } else {
                    // V1.9.229: an officer may cancel the FREE, members-only event of their own Sitzung (the board decides on a public or a paid one).
                    val locked = MeetingEventOfficerAccess.lockForOfficer(current = current, eventId = eventId)
                    val existing = locked.event
                    if (existing[EventTable.status] == EventStatus.CANCELLED) {
                        throw ConflictException("Diese Veranstaltung ist bereits abgesagt.")
                    }
                    MeetingEventOfficerAccess.requireMembersOnly(existing)
                    MeetingEventOfficerAccess.requireFreeForCancel(existing)
                    if (existing[EventTable.seriesId] != null && !existing[EventTable.seriesDetached]) throw EventNotLinkableException()
                    applyEventCancel(current = current, eventId = eventId, existing = existing, now = now) {
                        MeetingEventLinkAudit.record(
                            actor = current,
                            kind = MeetingEventLinkAuditKind.OFFICER_CANCELLED,
                            meetingId = locked.grant.meetingId,
                            eventId = eventId,
                            officerRole = locked.grant.officerRole,
                        )
                    }
                }
            }
        mailEventCancelledAll(notices = notices, eventTitle = dto.title, reason = reason)
        endConferencesBestEffort(listOf(eventId))
        return dto.copy(manageScope = if (isManager) EventManageScope.FULL else EventManageScope.MEETING_OFFICER)
    }

    /**
     * The shared body of `cancelEvent` (board AND officer path): [existing] is the event row, already locked by the caller; [beforeLifecycle]
     * runs after the registration rows are locked and before the link is dissolved (the officer audit entry goes there).
     */
    private fun applyEventCancel(
        current: CurrentMember,
        eventId: Uuid,
        existing: ResultRow,
        now: LocalDateTime,
        beforeLifecycle: () -> Unit,
    ): Pair<EventDto, List<EventCancellationNotice>> {
        if (existing[EventTable.status] == EventStatus.CANCELLED) {
            throw ConflictException("Diese Veranstaltung ist bereits abgesagt.")
        }
        EventStore.setStatus(id = eventId, status = EventStatus.CANCELLED, cancelledAt = now)
        val activeRegistrations =
            EventStore.listByEvent(eventId = eventId).filter { row ->
                row[EventRegistrationTable.status] !in EventRegistrationStatusSets.INACTIVE
            }
        activeRegistrations.forEach { row -> EventStore.cancelRegistration(id = row[EventRegistrationTable.id], now = now) }
        // V1.9.227: a cancelled event no longer announces a Sitzung -- dissolve the link here (the Sitzung stays untouched).
        // Deliberately AFTER the registration rows are locked: the audit entry locks the chain state and must be the LAST locking step.
        beforeLifecycle()
        MeetingEventLinkOperations.Lifecycle.onEventCancelled(actor = current, eventId = eventId)
        // Resolve every recipient's mail address/display name to a plain, transaction-free
        // value HERE, while the transaction is still open (Review CRITICAL fix): the mail
        // loop below runs AFTER this `transaction {}` block returns (by design -- see
        // `EventCapacityGuard` KDoc "MailDispatcher.enqueue must never run inside an open
        // transaction"), but `EventStore.memberEmailOrNull`/`.memberDisplayNameOrNull` run
        // their OWN fresh Exposed queries (unlike a `ResultRow` field access, which reads an
        // already-fetched value) and therefore throw `IllegalStateException("No transaction
        // in context.")` if called outside one. The previous code called them from inside
        // `mailEventCancelled` AFTER the transaction had already committed -- every
        // MEMBER-registrant cancellation notice (and every mail queued after the first such
        // member, member or guest) was silently lost, and the whole RPC call surfaced as an
        // uncaught 500 despite the cancellation itself having already committed.
        val notices =
            activeRegistrations.mapNotNull { row ->
                val memberId = row[EventRegistrationTable.memberId]
                val to = if (memberId != null) EventStore.memberEmailOrNull(memberId) else row[EventRegistrationTable.guestEmail]
                val name =
                    if (memberId != null) {
                        EventStore.memberDisplayNameOrNull(memberId) ?: ""
                    } else {
                        row[EventRegistrationTable.guestName] ?: ""
                    }
                to?.let { EventCancellationNotice(to = it, recipientName = name) }
            }
        val fresh = EventStore.getEventOrThrow(eventId).toEventDto(now = now, memberId = current.memberId, baseUrl = baseUrl)
        return fresh to notices
    }

    override suspend fun listRegistrations(eventId: String): List<EventRegistrationDto> {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        // Security-Review LOW fix (Welle V1.4.3.2 Fix-Runde): this call had no rate limit at all
        // since V1.4.3.1 -- every other BOARD/ADMIN management call in this class goes through
        // requireWithinRate (60/min); this one was simply missed.
        requireWithinRate(current.memberId)
        val id = eventId.toEventUuid()
        return transaction {
            EventStore.getEventOrThrow(id)
            EventStore.listByEvent(eventId = id).map { it.toRegistrationDto() }
        }
    }

    override suspend fun registerSelf(eventId: String): EventRegistrationResultDto =
        registerSelfInternal(eventId = eventId, rawMessage = null)

    override suspend fun registerSelfWithMessage(
        eventId: String,
        message: String?,
    ): EventRegistrationResultDto = registerSelfInternal(eventId = eventId, rawMessage = message)

    /** V1.9.204 -- order: identity, rate limit, message check (a too-long text is a BadRequest and never reaches the registration). */
    private suspend fun registerSelfInternal(
        eventId: String,
        rawMessage: String?,
    ): EventRegistrationResultDto {
        val current = resolveCurrentMember(call)
        requireWithinRate(current.memberId)
        val message =
            when (val outcome = EventRegistrationMessage.normalize(rawMessage)) {
                is EventRegistrationMessage.Outcome.Ok -> outcome.value
                EventRegistrationMessage.Outcome.TooLong -> throw BadRequestException(EventRegistrationMessage.TOO_LONG_TEXT)
            }
        val id = eventId.toEventUuid()
        val result = MemberEventSelfRegistration(submission).register(memberId = current.memberId, eventId = id, message = message)
        return when (result) {
            is EventRegistrationResult.Confirmed ->
                EventRegistrationResultDto(registration = fetchRegistrationDto(result.registrationId), checkoutRedirectUrl = null)
            is EventRegistrationResult.Waitlisted ->
                EventRegistrationResultDto(registration = fetchRegistrationDto(result.registrationId), checkoutRedirectUrl = null)
            is EventRegistrationResult.PaymentRequired ->
                EventRegistrationResultDto(
                    registration = fetchRegistrationDto(result.registrationId),
                    checkoutRedirectUrl = result.redirectUrl,
                )
            // Only `submit(deferCheckout = true)` (the public guest form) produces this; the member path never defers. Mapped to what the
            // member would see without a redirect, so a future caller that does defer still gets a registered seat back.
            is EventRegistrationResult.PaymentLinkSent ->
                EventRegistrationResultDto(registration = fetchRegistrationDto(result.registrationId), checkoutRedirectUrl = null)
            EventRegistrationResult.AlreadyRegistered -> throw ConflictException("Sie sind für diese Veranstaltung bereits angemeldet.")
            EventRegistrationResult.EventNotAvailable -> throw ConflictException(
                "Diese Veranstaltung ist derzeit nicht für Anmeldungen geöffnet.",
            )
            EventRegistrationResult.WaitlistFull -> throw ConflictException("Die Warteliste dieser Veranstaltung ist voll.")
            EventRegistrationResult.GatewayUnavailable -> throw ConflictException("Zahlungsabwicklung derzeit nicht verfügbar.")
            is EventRegistrationResult.PaymentFailed -> throw ConflictException("Zahlungsvorgang konnte nicht gestartet werden.")
        }
    }

    /**
     * V1.9.204 -- BOARD/ADMIN. Order: role check, rate limit, id parse, then ONE read transaction. The rows carry the EFFECTIVE status (a lapsed
     * `PENDING_PAYMENT` hold is shown as `EXPIRED`) and are the only registration DTOs that include the registrant message.
     */
    override suspend fun getRegistrationOverview(eventId: String): EventRegistrationOverviewDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        val id = eventId.toEventUuid()
        val now = DbClock.nowLocalDateTime()
        return transaction {
            val event = EventStore.getEventOrThrow(id)
            val capacity = event[EventTable.capacity]
            val loaded = EventStore.listByEvent(eventId = id, limit = MAX_OVERVIEW_ROWS + 1)
            val truncated = loaded.size > MAX_OVERVIEW_ROWS
            val rows = loaded.take(MAX_OVERVIEW_ROWS)
            val occupied = EventStore.countOccupied(eventId = id, now = now)
            val byStatus = EventStore.countByStatus(id)
            val waitlisted = byStatus.getValue(EventRegistrationStatus.WAITLISTED)
            val lapsed = EventStore.countLapsedHolds(eventId = id, now = now)
            val inactive =
                byStatus.getValue(EventRegistrationStatus.CANCELLED) + byStatus.getValue(EventRegistrationStatus.EXPIRED) + lapsed
            val dtos =
                rows
                    .map { it.toOverviewRegistrationDto(now) }
                    .sortedWith(
                        compareBy<EventRegistrationDto> { overviewRank(it.status) }
                            .thenBy(nullsLast()) { it.waitlistPosition },
                    )
            EventRegistrationOverviewDto(
                eventId = id.toString(),
                capacity = capacity,
                activeCount = occupied,
                waitlistedCount = waitlisted,
                inactiveCount = inactive,
                freeSeats = capacity?.let { (it - occupied).coerceAtLeast(0) },
                withMessageCount = EventStore.countWithMessage(id),
                rows = dtos,
                truncated = truncated,
            )
        }
    }

    override suspend fun cancelOwnRegistration(eventId: String): EventRegistrationDto {
        val current = resolveCurrentMember(call)
        requireWithinRate(current.memberId)
        val id = eventId.toEventUuid()
        val now = DbClock.nowLocalDateTime()
        val (registrationId, promotions) =
            EventCapacityGuard.withEventLock(eventId = id, now = now) { _ ->
                val reg =
                    EventStore.findOwnActiveRegistration(eventId = id, memberId = current.memberId)
                        ?: throw NotFoundException("Keine aktive Anmeldung für diese Veranstaltung gefunden.")
                val regId = reg[EventRegistrationTable.id]
                EventStore.cancelRegistration(id = regId, now = now)
                regId
            }
        promotions.forEach { it.mailPromotion(mailDispatcher = mailDispatcher, language = mailLang()) }
        return fetchRegistrationDto(registrationId)
    }

    /** V1.9.35 -- see [IEventService.listOpenEventRefunds]. */
    override suspend fun listOpenEventRefunds(): List<EventRefundDto> {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        return transaction { EventRefunds.listOpen() }
    }

    /**
     * V1.9.35 -- see [IEventService.markEventRefunded]. The audit entry is value-free (no name, no
     * amount) and is written only on success, in the same transaction as the marking. Its entityId
     * is the `payment_transaction.id` of the newest COMPLETED session (matches
     * `PAYMENT_TRANSACTION`); without one nothing is marked.
     */
    override suspend fun markEventRefunded(registrationId: String): EventRefundDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        val regId = runCatching { Uuid.parse(registrationId) }.getOrNull() ?: throw refundNotOpen()
        return transaction {
            val now = DbClock.nowLocalDateTime()
            val txId = EventRefunds.latestPaymentTransactionId(regId) ?: throw refundNotOpen()
            if (EventRefunds.markRefunded(registrationId = regId, actor = current.memberId, now = now) == 0) throw refundNotOpen()
            AuditLogRecorder.record(
                actorMemberId = current.memberId,
                actorRole = current.role,
                entityType = AuditEntityType.PAYMENT_TRANSACTION,
                entityId = txId,
                action = AuditAction.UPDATE,
                after = AuditMarkers.EVENT_REFUND_MARKED,
                occurredAt = now,
            )
            EventRefunds.toDto(EventStore.getRegistrationOrThrow(regId))
        }
    }

    private fun refundNotOpen() = ConflictException("Diese Erstattung ist nicht offen.")

    /**
     * V1.9.35 -- see [IEventService.resumeOwnEventPayment]. The RPC only takes the event id and
     * finds the registration through the caller's own member id, so a foreign registration cannot
     * be addressed. The amount is re-read server-side under the event lock by `resumeCheckout`.
     */
    override suspend fun resumeOwnEventPayment(eventId: String): EventRegistrationResultDto {
        val current = resolveCurrentMember(call)
        requireWithinRate(current.memberId)
        val id = runCatching { Uuid.parse(eventId) }.getOrNull() ?: throw resumeRefused()
        val regId =
            transaction {
                EventStore
                    .findOwnActiveRegistration(eventId = id, memberId = current.memberId)
                    ?.takeIf { it[EventRegistrationTable.status] == EventRegistrationStatus.PENDING_PAYMENT }
                    ?.get(EventRegistrationTable.id)
            } ?: throw resumeRefused()
        return when (val r = submission.resumeCheckout(eventId = id, registrationId = regId)) {
            is EventRegistrationResult.PaymentRequired ->
                EventRegistrationResultDto(registration = fetchRegistrationDto(r.registrationId), checkoutRedirectUrl = r.redirectUrl)
            else -> throw resumeRefused()
        }
    }

    private fun resumeRefused() = ConflictException("Die Zahlung kann nicht fortgesetzt werden.")

    override suspend fun sweepEvent(id: String): EventDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        val eventId = id.toEventUuid()
        val now = DbClock.nowLocalDateTime()
        val (dto, promotions) =
            EventCapacityGuard.withEventLock(eventId = eventId, now = now) { event ->
                event.toEventDto(now = now, memberId = current.memberId, baseUrl = baseUrl)
            }
        promotions.forEach { it.mailPromotion(mailDispatcher = mailDispatcher, language = mailLang()) }
        return dto
    }

    override suspend fun openCheckIn(eventId: String): EventCheckInRosterDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        // NOT requireWithinRate/writeRateLimiter (60/min) -- the client re-calls this after EVERY
        // successful checkInByCode/checkInRegistration to refresh the roster (see
        // EventCheckInScreen.refreshRoster/submitCode), so it needs the same 240/min door-scanning
        // budget as the check-in calls themselves, or a busy door desk starts throwing "too many
        // requests" on the roster refresh alone even though every check-in itself still succeeds
        // (review finding, Welle V1.4.3.2).
        requireWithinCheckInRate(current.memberId)
        val id = eventId.toEventUuid()
        val now = DbClock.nowLocalDateTime()
        return transaction {
            val event = EventStore.getEventOrThrow(id)
            // Idempotent nachausstellung: every CONFIRMED row without a ticket yet gets one -- a
            // no-op on every call after the first (EventTicketIssuer.issueIfMissing's own guard).
            // The minted raw codes themselves are deliberately discarded here -- this sweep exists
            // to satisfy chk_event_registration_checkin_ticket / enable list-based check-in for
            // V1.4.3.1-era registrations, NOT to (re-)deliver a ticket mail; a registrant who wants
            // their ticket link uses `reissueTicket`.
            EventTicketIssuer.listConfirmedWithoutTicket(id).forEach { row ->
                EventTicketIssuer.issueIfMissing(registrationId = row[EventRegistrationTable.id], now = now)
            }
            // Security-Review LOW fix (Welle V1.4.3.2 Fix-Runde): capped roster read, NOT the plain
            // `EventStore.listByEvent` -- see `EventStore.listByEventForCheckIn` KDoc for why an
            // unbounded roster here is a response-size/egress concern on this exact endpoint.
            val rows = EventStore.listByEventForCheckIn(id)
            // Security-Review MAJOR fix (N+1 / DoS): resolve every participant's and every
            // check-in actor's member info in ONE bulk query up front instead of up to three
            // single-row lookups PER row below -- see `EventStore.memberInfoByIds` KDoc.
            val memberIds =
                rows.flatMap { row -> listOfNotNull(row[EventRegistrationTable.memberId], row[EventRegistrationTable.checkedInBy]) }
            val memberInfo = EventStore.memberInfoByIds(memberIds)
            val checkInRows =
                rows.map { row ->
                    val memberId = row[EventRegistrationTable.memberId]
                    val displayName =
                        (memberId?.let { memberInfo[it]?.displayName } ?: row[EventRegistrationTable.guestName])
                            ?: "(ohne Namen)"
                    val checkedInBy = row[EventRegistrationTable.checkedInBy]
                    EventCheckInRowDto(
                        registrationId = row[EventRegistrationTable.id].toString(),
                        displayName = displayName,
                        status = row[EventRegistrationTable.status],
                        email = memberId?.let { memberInfo[it]?.email } ?: row[EventRegistrationTable.guestEmail],
                        checkedInAt = row[EventRegistrationTable.checkedInAt],
                        checkedInByDisplayName = checkedInBy?.let { memberInfo[it]?.displayName },
                        hasTicket = row[EventRegistrationTable.ticketCodeSha256] != null,
                    )
                }
            EventCheckInRosterDto(
                eventId = id.toString(),
                eventTitle = event[EventTable.title],
                startsAt = event[EventTable.startsAt],
                locationText = event[EventTable.locationText],
                rows = checkInRows,
                confirmedCount = checkInRows.count { it.status == EventRegistrationStatus.CONFIRMED },
                checkedInCount = checkInRows.count { it.checkedInAt != null },
            )
        }
    }

    override suspend fun checkInByCode(
        eventId: String,
        code: String,
    ): EventCheckInResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinCheckInRate(current.memberId)
        val id = eventId.toEventUuid()
        val now = DbClock.nowLocalDateTime()
        return transaction {
            EventStore.getEventOrThrow(id)
            EventCheckIn.byCode(eventId = id, rawInput = code, actorMemberId = current.memberId, now = now)
        }
    }

    override suspend fun checkInRegistration(
        eventId: String,
        registrationId: String,
    ): EventCheckInResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinCheckInRate(current.memberId)
        val id = registrationId.toEventUuid()
        val boundEventId = eventId.toEventUuid()
        val now = DbClock.nowLocalDateTime()
        return transaction {
            EventCheckIn.byRegistration(eventId = boundEventId, registrationId = id, actorMemberId = current.memberId, now = now)
        }
    }

    override suspend fun reissueTicket(registrationId: String) {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        val id = registrationId.toEventUuid()
        val now = DbClock.nowLocalDateTime()
        // Resolve the recipient/event details INSIDE the transaction (member email/display-name
        // lookups need one, see EventService.cancelEvent's own CRITICAL-fix KDoc), send the mail
        // only AFTER it commits.
        val mail =
            transaction {
                val registration = EventStore.getRegistrationOrThrow(id)
                val ticket =
                    EventTicketIssuer.reissue(registrationId = id, now = now)
                        ?: throw ConflictException("Ticket kann nur für eine bestätigte Anmeldung neu ausgestellt werden.")
                val memberId = registration[EventRegistrationTable.memberId]
                val to = memberId?.let { EventStore.memberEmailOrNull(it) } ?: registration[EventRegistrationTable.guestEmail]
                val name = memberId?.let { EventStore.memberDisplayNameOrNull(it) } ?: registration[EventRegistrationTable.guestName]
                val event = EventStore.getEventOrThrow(registration[EventRegistrationTable.eventId])
                if (to == null) {
                    null
                } else {
                    ReissueMail(
                        to = to,
                        recipientName = name ?: to,
                        eventTitle = event[EventTable.title],
                        slug = event[EventTable.slug],
                        rawCode = ticket.rawCode,
                    )
                }
            }
        if (mail != null) {
            val ticketUrl = EventTicketPolicy.ticketUrl(baseUrl = baseUrl, slug = mail.slug, rawCode = mail.rawCode)
            // V1.9.335 -- single-language mail in the instance language; name/title are HTML-escaped inside EventMailTemplates.
            val rendered =
                EventMailTemplates.ticketReissued(
                    eventTitle = mail.eventTitle,
                    recipientName = mail.recipientName,
                    ticketUrl = ticketUrl,
                    language = mailLang(),
                )
            mailDispatcher.enqueue(
                to = mail.to,
                subject = rendered.subject,
                plainTextBody = rendered.plainText,
                htmlBody = rendered.html,
                purpose = "event-ticket-reissue",
            )
        }
    }

    /** Resolved recipient details for [reissueTicket]'s mail -- gathered inside the transaction, sent after commit. */
    private data class ReissueMail(
        val to: String,
        val recipientName: String,
        val eventTitle: String,
        val slug: String,
        val rawCode: String,
    )

    // ── Dritte Folgewelle "Wiederkehrende Veranstaltungen" -- RPC-Verdrahtung ────────────────────

    override suspend fun previewSeries(
        startsAt: LocalDateTime,
        endsAt: LocalDateTime,
        rule: RecurrenceRuleInput,
    ): SeriesPreviewDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinSeriesPreviewRate(current.memberId)
        return when (val built = RecurrenceRuleBuilder.build(rule = rule, dtstart = startsAt, zone = seriesZone)) {
            is RecurrenceRuleBuilder.Result.Invalid -> SeriesPreviewDto(valid = false, errors = built.messages)
            is RecurrenceRuleBuilder.Result.Ok -> {
                val occurrences =
                    runCatching { RecurrenceExpander.expand(rrule = built.rrule, dtstart = startsAt, zone = seriesZone) }
                        .getOrElse { ex ->
                            return SeriesPreviewDto(
                                valid = false,
                                errors =
                                    listOf(
                                        ex.message ?: "Ungültige Wiederholungsregel.",
                                    ),
                            )
                        }
                val sentence = RecurrenceSentence.build(rule = rule, occurrences = occurrences, templateEndTime = endsAt)
                SeriesPreviewDto(
                    valid = true,
                    count = occurrences.size,
                    first = occurrences.firstOrNull(),
                    last = occurrences.lastOrNull(),
                    sentence = sentence,
                )
            }
        }
    }

    override suspend fun createEventSeries(
        input: EventInput,
        rule: RecurrenceRuleInput,
    ): EventSeriesCreateResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        val now = DbClock.nowLocalDateTime()
        val normalized = EventPolicy.normalizedOnline(input)
        EventPolicy.validate(input = normalized, wallNow = OrganizationTimeZone.wallNowOf(now))
        requireLapisOnlineAvailable(kind = normalized.onlineKind)
        val durationMinutes = minutesBetween(startsAt = normalized.startsAt, endsAt = normalized.endsAt)
        if (durationMinutes <= 0 ||
            durationMinutes > EventSeriesLimits.MAX_INSTANCE_DURATION_MINUTES
        ) {
            throw BadRequestException(
                "Die Dauer einer Serien-Instanz muss zwischen 1 und " +
                    "${EventSeriesLimits.MAX_INSTANCE_DURATION_MINUTES} Minuten liegen.",
            )
        }
        // Server re-validates the RRULE regardless of any prior previewSeries call -- never trust
        // a client-supplied raw string, only the typed RecurrenceRuleInput.
        val built = RecurrenceRuleBuilder.build(rule = rule, dtstart = normalized.startsAt, zone = seriesZone)
        val rrule =
            when (built) {
                is RecurrenceRuleBuilder.Result.Invalid -> throw BadRequestException(built.messages.joinToString("; "))
                is RecurrenceRuleBuilder.Result.Ok -> built.rrule
            }
        return transaction {
            resolveEncounterSpace(input = normalized, existing = null)
            // V1.9.356: refuse a consent the instance cannot honour BEFORE anything is written.
            if (normalized.translationConsent == true) requireTranslationAvailable()
            if (EventStore.countActiveSeries(OrganizationTimeZone.wallNowOf(now)) >=
                EventSeriesLimits.MAX_ACTIVE_SERIES_PER_ORG
            ) {
                throw ConflictException(
                    "Es sind bereits " +
                        "${EventSeriesLimits.MAX_ACTIVE_SERIES_PER_ORG} aktive Serien vorhanden.",
                )
            }
            val seriesId = Uuid.random()
            EventStore.insertSeries(
                id = seriesId,
                rrule = rrule,
                dtstart = normalized.startsAt,
                timezone = seriesZone.id,
                durationMinutes = durationMinutes,
                splitFromSeriesId = null,
                createdBy = current.memberId,
                createdAt = now,
            )
            val createdIds =
                EventSeriesMaterializer.materialize(
                    seriesId = seriesId,
                    rrule = rrule,
                    dtstart = normalized.startsAt,
                    zone = seriesZone,
                    durationMinutes = durationMinutes,
                    template = normalized,
                    createdBy = current.memberId,
                    now = now,
                    captureActor = current,
                    translationConsentActor = current,
                )
            val firstEvent =
                EventStore
                    .getEventOrThrow(
                        createdIds.first(),
                    ).toEventDto(now = now, memberId = current.memberId, baseUrl = baseUrl)
            EventSeriesCreateResultDto(
                seriesId = seriesId.toString(),
                createdEventIds = createdIds.map { it.toString() },
                firstEvent = firstEvent,
            )
        }
    }

    override suspend fun impactOfSeriesEdit(
        eventId: String,
        scope: EventSeriesEditScope,
    ): EventSeriesImpactDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinSeriesPreviewRate(current.memberId)
        val id = eventId.toEventUuid()
        val wallNow = OrganizationTimeZone.wallNowOf(DbClock.nowLocalDateTime())
        return transaction {
            computeSeriesImpact(id = id, scope = scope, wallNow = wallNow).impact
        }
    }

    override suspend fun updateSeriesEvent(
        eventId: String,
        input: EventInput,
        scope: EventSeriesEditScope,
    ): EventSeriesEditResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        val now = DbClock.nowLocalDateTime()
        val wallNow = OrganizationTimeZone.wallNowOf(now)
        val normalized = EventPolicy.normalizedOnline(input)
        EventPolicy.validate(input = normalized, wallNow = wallNow)
        val id = eventId.toEventUuid()
        val durationMinutes = minutesBetween(startsAt = normalized.startsAt, endsAt = normalized.endsAt)
        // The segment duration (ICS master, split) is stored: only a series-wide write is bound by it.
        if (scope != EventSeriesEditScope.THIS) requireSeriesDuration(durationMinutes)
        return transaction {
            val computed = computeSeriesImpact(id = id, scope = scope, wallNow = wallNow)
            val clicked = EventStore.getEventOrThrow(id)
            // Like the single-event path: only a CHANGE of the online kind needs conferencing on this server.
            if (normalized.onlineKind != clicked[EventTable.onlineKind]) requireLapisOnlineAvailable(kind = normalized.onlineKind)
            // Only a transition false -> true needs the switch and an operator service (see applyTranslationConsent).
            if (normalized.translationConsent == true && computed.rows.any { !it[EventTable.translationConsent] }) {
                requireTranslationAvailable()
            }
            val result =
                EventSeriesMaterializer.applyEdit(
                    scope = scope,
                    scopePlan = computed.scopePlan,
                    seriesId = computed.seriesId,
                    newTemplate = normalized,
                    durationMinutes = durationMinutes,
                    createdBy = current.memberId,
                    now = now,
                    rows = computed.rows,
                    clickedCoverImageId = clicked[EventTable.coverImageId],
                    resolveSpace = { row -> resolveEncounterSpace(input = normalized, existing = row) },
                    actor = current,
                    wallNow = wallNow,
                )
            EventSeriesEditResultDto(
                affectedEventCount = result.affectedEventIds.size,
                affectedRegistrationCount = EventStore.countActiveRegistrationsForEvents(result.affectedEventIds),
                skipped = result.skipped,
                changedEventIds = result.affectedEventIds.map { it.toString() },
            )
        }
    }

    override suspend fun cancelSeriesEvent(
        eventId: String,
        scope: EventSeriesEditScope,
        reason: String,
    ): EventSeriesEditResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        if (reason.isBlank()) throw BadRequestException("Begründung ist erforderlich.")
        val now = DbClock.nowLocalDateTime()
        val id = eventId.toEventUuid()
        val outcome =
            transaction {
                val computed = computeSeriesImpact(id = id, scope = scope, wallNow = OrganizationTimeZone.wallNowOf(now))
                val result =
                    EventSeriesMaterializer.deleteOrCancel(
                        scope = scope,
                        scopePlan = computed.scopePlan,
                        seriesId = computed.seriesId,
                        now = now,
                        rows = computed.rows,
                    )
                // V1.9.227: a cancelled (not a hard-deleted -- that row is gone, the FK is ON DELETE SET NULL) occurrence dissolves a Sitzung link.
                result.affectedEventIds.forEach { affectedId ->
                    if (EventStore.getEventOrNull(affectedId)?.get(EventTable.status) == EventStatus.CANCELLED) {
                        MeetingEventLinkOperations.Lifecycle.onEventCancelled(actor = current, eventId = affectedId)
                    }
                }
                SeriesCancelOutcome(
                    dto =
                        EventSeriesEditResultDto(
                            affectedEventCount = result.affectedEventIds.size,
                            affectedRegistrationCount = result.notices.size,
                            changedEventIds = result.affectedEventIds.map { it.toString() },
                        ),
                    notices = result.notices,
                    eventTitle = computed.title,
                    affectedEventIds = result.affectedEventIds,
                    freedCoverIds = result.freedCoverIds,
                )
            }
        // V1.9.356: only after the commit -- a rollback must never leave a row pointing at a deleted file.
        outcome.freedCoverIds.forEach { deleteCoverFile(it) }
        // V1.9.113: a cancelled occurrence ends its conference right now (a hard-deleted one has no conference row any more).
        endConferencesBestEffort(outcome.affectedEventIds)
        mailEventCancelledAll(
            notices = outcome.notices.map { notice -> EventCancellationNotice(to = notice.to, recipientName = notice.recipientName) },
            eventTitle = outcome.eventTitle,
            reason = reason,
        )
        return outcome.dto
    }

    // ── V1.9.356 "Serie verlängern" / series capture release ─────────────────────────────────────

    override suspend fun setSeriesCaptureAllowed(
        eventId: String,
        scope: EventSeriesEditScope,
        allowed: Boolean,
    ): EventSeriesEditResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        val id = eventId.toEventUuid()
        val wallNow = OrganizationTimeZone.wallNowOf(DbClock.nowLocalDateTime())
        val outcome =
            transaction {
                // Same check as the single-event path: switching ON needs the instance switch.
                if (allowed && !EventCaptureSettingsStore.load().startAllowed()) throw EventCaptureChangeLockedException()
                val snapshot = EventStore.getEventOrThrow(id)
                val seriesId = snapshot[EventTable.seriesId] ?: throw ConflictException("Dieser Termin gehört zu keiner Serie.")
                // Global lock order: line, event rows, room rows, audit.
                val lineage = EventSeriesLineage.lockLineage(seriesId)
                val clicked = EventStore.getEventOrThrow(id)
                if (scope != EventSeriesEditScope.THIS && clicked[EventTable.seriesDetached]) {
                    throw ConflictException("Dieser Termin wurde bereits aus der Serie gelöst.")
                }
                val inScope = EventSeriesLineage.rowsInScope(lineage = lineage, clicked = clicked, scope = scope)
                val ids = inScope.map { it[EventTable.id] }.sortedBy { it.toString() }
                ids.forEach { EventStore.lockEventForUpdate(it) }
                val locked =
                    EventSeriesLineage.rowsInScope(lineage = lineage, clicked = EventStore.getEventOrThrow(id), scope = scope)
                val classified = EventSeriesScopeClassifier.classify(rows = locked, scope = scope, wallNow = wallNow, skipPast = true)
                val rows = classified.write.sortedBy { it[EventTable.id].toString() }
                rows
                    .mapNotNull { EventCaptureLock.roomIdOf(it[EventTable.id]) }
                    .sortedBy { it.toString() }
                    .forEach { lockConferenceRoom(it) }
                val skipped = classified.skipped.toMutableList()
                val changed = mutableListOf<Uuid>()
                val audits = mutableListOf<CaptureAuditDraft>()
                for (row in rows) {
                    val (result, audit) = applyCaptureAllowedLocked(row = row, allowed = allowed)
                    when (result) {
                        CaptureApplyOutcome.CHANGED -> changed += row[EventTable.id]
                        CaptureApplyOutcome.RUNNING ->
                            skipped += EventSeriesScopeClassifier.skippedDto(row = row, reason = SeriesSkipReason.CAPTURE_RUNNING)
                        CaptureApplyOutcome.NOT_APPLICABLE ->
                            skipped += EventSeriesScopeClassifier.skippedDto(row = row, reason = SeriesSkipReason.CAPTURE_NOT_APPLICABLE)
                        CaptureApplyOutcome.UNCHANGED -> Unit
                    }
                    audit?.let { audits += it }
                }
                // AuditLogRecorder.record is the LAST lock-taking operation of the transaction.
                audits.forEach { recordCaptureAudit(actor = current, draft = it) }
                changed to
                    EventSeriesEditResultDto(
                        affectedEventCount = changed.size,
                        affectedRegistrationCount = EventStore.countActiveRegistrationsForEvents(changed),
                        skipped = skipped,
                        changedEventIds = changed.map { it.toString() },
                    )
            }
        // After the commit, never in a transaction. Best-effort.
        outcome.first.forEach { EventCaptureLiveBroadcaster.notifyConsentChanged(it) }
        return outcome.second
    }

    override suspend fun previewSeriesExtension(
        eventId: String,
        input: SeriesExtensionInput,
    ): SeriesExtensionPreviewDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinSeriesPreviewRate(current.memberId)
        requireExtensionInputBounds(input)
        val id = eventId.toEventUuid()
        val now = DbClock.nowLocalDateTime()
        val wallNow = OrganizationTimeZone.wallNowOf(now)
        return transaction {
            val orgToday = OrganizationTimeZone.today()
            val row = EventStore.getEventOrThrow(id)
            val seriesId = row[EventTable.seriesId] ?: throw ConflictException("Dieser Termin gehört zu keiner Serie.")
            val lineage = EventSeriesLineage.load(seriesId)
            val rows = EventSeriesLineage.rowsOf(lineage)
            val template = EventSeriesExtension.templateOf(rows)
            val base =
                SeriesExtensionPreviewDto(
                    candidates = emptyList(),
                    newCount = 0,
                    futureCountAfter = rows.count { it[EventTable.startsAt] >= wallNow },
                    maxFuture = EventSeriesLimits.MAX_INSTANCES_PER_SERIES,
                    templateStartsAt = template?.get(EventTable.startsAt),
                    minDate = EventSeriesExtension.minDate(lineage = lineage, mode = input.mode, orgToday = orgToday),
                    maxDate = EventSeriesExtension.horizonDate(orgToday),
                    previewToken = EventSeriesExtension.token(lineage = lineage, rows = rows, input = input, orgToday = orgToday),
                )
            val empty =
                when (input.mode) {
                    SeriesExtensionMode.UNTIL_DATE -> input.untilDate == null
                    SeriesExtensionMode.EXTRA_DATES -> input.extraDates.isEmpty()
                }
            if (empty && template != null) return@transaction base
            val plan =
                try {
                    EventSeriesExtension
                        .plan(lineage = lineage, rows = rows, input = input, wallNow = wallNow, orgToday = orgToday)
                        .also { requireExtensionTemplateUsable(it.template) }
                } catch (e: BadRequestException) {
                    return@transaction base.copy(errors = listOf(e.message ?: "Die Serie kann so nicht verlängert werden."))
                }
            val duration = EventSeriesExtension.durationOf(plan.template)
            val roomId = plan.template[EventTable.roomId]
            // Read only: no room lock in a preview.
            val candidates =
                plan.toCreate.map { start ->
                    val busy =
                        roomId != null &&
                            EventRoomStore.findOverlapping(
                                roomId = roomId,
                                startsAt = start,
                                endsAt = EventSeriesExtension.plusMinutes(start = start, minutes = duration),
                                excludingEventId = null,
                            ) != null
                    EventSeriesExtension.candidate(
                        start = start,
                        durationMinutes = duration,
                        reason = if (busy) SeriesSkipReason.ROOM_CONFLICT else null,
                    )
                }
            val newCount = candidates.count { it.skipReason == null }
            base.copy(
                candidates = (candidates + plan.rejected).sortedBy { it.startsAt },
                newCount = newCount,
                futureCountAfter = base.futureCountAfter + newCount,
            )
        }
    }

    override suspend fun extendSeries(
        eventId: String,
        input: SeriesExtensionInput,
        previewToken: String,
    ): EventSeriesEditResultDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        requireExtensionInputBounds(input)
        val id = eventId.toEventUuid()
        val now = DbClock.nowLocalDateTime()
        val wallNow = OrganizationTimeZone.wallNowOf(now)
        return try {
            transaction {
                // A unique violation means a concurrent extension: never silently run the block again.
                maxAttempts = 1
                extendSeriesLocked(current = current, id = id, input = input, previewToken = previewToken, now = now, wallNow = wallNow)
            }
        } catch (e: Exception) {
            if (!e.isUniqueViolation()) throw e
            throw seriesChanged()
        }
    }

    private fun seriesChanged() = ConflictException("Die Serie wurde inzwischen geändert. Bitte Vorschau neu laden.")

    private fun requireExtensionInputBounds(input: SeriesExtensionInput) {
        if (input.extraDates.size > EventSeriesLimits.MAX_EXTRA_DATES_PER_REQUEST) {
            throw BadRequestException("Bitte 1 bis ${EventSeriesLimits.MAX_EXTRA_DATES_PER_REQUEST} Termine angeben.")
        }
    }

    /** Body of [extendSeries]; runs in the transaction. Lock order: line, (new rows), room rows, audit. */
    private fun extendSeriesLocked(
        current: CurrentMember,
        id: Uuid,
        input: SeriesExtensionInput,
        previewToken: String,
        now: LocalDateTime,
        wallNow: LocalDateTime,
    ): EventSeriesEditResultDto {
        val orgToday = OrganizationTimeZone.today()
        val snapshot = EventStore.getEventOrThrow(id)
        val seriesId = snapshot[EventTable.seriesId] ?: throw ConflictException("Dieser Termin gehört zu keiner Serie.")
        val lineage = EventSeriesLineage.lockLineage(seriesId)
        val rows = EventSeriesLineage.rowsOf(lineage)
        val expected = EventSeriesExtension.token(lineage = lineage, rows = rows, input = input, orgToday = orgToday)
        if (!EventSeriesExtension.tokensMatch(a = expected, b = previewToken)) throw seriesChanged()
        val plan = EventSeriesExtension.plan(lineage = lineage, rows = rows, input = input, wallNow = wallNow, orgToday = orgToday)
        val duration = EventSeriesExtension.durationOf(plan.template)
        requireSeriesDuration(duration)
        val templateRow = plan.template
        requireExtensionTemplateUsable(templateRow)
        val roomId = templateRow[EventTable.roomId]
        val skipped = plan.rejected.map { SeriesSkippedOccurrenceDto(eventId = null, startsAt = it.startsAt, reason = it.skipReason!!) }
        val roomBusy = mutableListOf<SeriesSkippedOccurrenceDto>()
        val starts =
            plan.toCreate.filter { start ->
                val busy =
                    roomId != null &&
                        EventRoomCollisionGuard.overlaps(
                            roomId = roomId,
                            startsAt = start,
                            endsAt = EventSeriesExtension.plusMinutes(start = start, minutes = duration),
                            excludingEventId = null,
                        )
                if (busy) roomBusy += SeriesSkippedOccurrenceDto(eventId = null, startsAt = start, reason = SeriesSkipReason.ROOM_CONFLICT)
                !busy
            }
        if (starts.isEmpty()) throw BadRequestException("Es gibt keinen Termin, der angelegt werden kann.")
        val lineHadActive = rows.any { it[EventTable.endsAt] > wallNow && it[EventTable.status] != EventStatus.CANCELLED }
        if ((!lineHadActive || plan.newSegment != null) &&
            EventStore.countActiveSeries(wallNow) >= EventSeriesLimits.MAX_ACTIVE_SERIES_PER_ORG
        ) {
            throw ConflictException("Es sind bereits ${EventSeriesLimits.MAX_ACTIVE_SERIES_PER_ORG} aktive Serien vorhanden.")
        }

        val newSegment = plan.newSegment
        val segmentId =
            if (newSegment != null) {
                val newId = Uuid.random()
                EventStore.insertSeries(
                    id = newId,
                    rrule = newSegment.rrule,
                    dtstart = newSegment.dtstart,
                    timezone = plan.target.zone.id,
                    durationMinutes = duration,
                    splitFromSeriesId = plan.target.id,
                    createdBy = current.memberId,
                    createdAt = now,
                )
                newId
            } else {
                plan.inPlaceRrule?.let { EventStore.updateSeriesRrule(id = plan.target.id, rrule = it) }
                plan.target.id
            }
        if (input.mode == SeriesExtensionMode.EXTRA_DATES) {
            EventStore.insertExtraDates(seriesId = segmentId, dates = starts, now = now)
        }
        // 1:1 from the template, never EventCaptureDefaults: only while the instance switch is on and the kind is a Lapis conference.
        val released =
            templateRow[EventTable.captureAllowed] &&
                templateRow[EventTable.onlineKind] == EventOnlineKind.LAPIS_CONFERENCE &&
                EventCaptureSettingsStore.load().startAllowed()
        val template =
            EventSeriesMaterializer.EventTemplate(
                title = templateRow[EventTable.title],
                description = templateRow[EventTable.description],
                locationText = templateRow[EventTable.locationText],
                onlineUrl = templateRow[EventTable.onlineUrl],
                capacity = templateRow[EventTable.capacity],
                feeAmount = templateRow[EventTable.feeAmount],
                feeCurrency = templateRow[EventTable.feeCurrency],
                visibility = templateRow[EventTable.visibility],
                registrationOffsetMinutes =
                    EventSeriesMaterializer.registrationOffset(
                        registrationClosesAt = templateRow[EventTable.registrationClosesAt],
                        startsAt = templateRow[EventTable.startsAt],
                    ),
                roomId = roomId,
                status = templateRow[EventTable.status],
                summary = templateRow[EventTable.summary],
                coverImageAlt = templateRow[EventTable.coverImageAlt],
                coverImageId = templateRow[EventTable.coverImageId],
                onlineUrlPublic = templateRow[EventTable.onlineUrlPublic],
                onlineKind = templateRow[EventTable.onlineKind],
                encounterSpaceId = templateRow[EventTable.encounterSpaceId],
                captureAllowed = released,
                translationConsent = templateRow[EventTable.translationConsent],
            )
        val created =
            EventSeriesMaterializer.materializeAt(
                seriesId = segmentId,
                starts = starts,
                durationMinutes = duration,
                template = template,
                templateEventId = templateRow[EventTable.id],
                createdBy = current.memberId,
                now = now,
            )
        // Audit records last: ids, counters and flags only -- never a text.
        if (template.translationConsent) {
            created.forEach { EventSeriesMaterializer.auditTranslationConsent(actor = current, eventId = it, before = false, after = true) }
        }
        if (released) {
            created.forEach {
                recordCaptureAudit(
                    actor = current,
                    draft =
                        CaptureAuditDraft(
                            eventId = it,
                            action = AuditAction.CREATE,
                            before = null,
                            after = "{\"eventId\":\"$it\",\"captureAllowed\":true,\"source\":\"extension\"}",
                        ),
                )
            }
        }
        AuditLogRecorder.record(
            actorMemberId = current.memberId,
            actorRole = current.role,
            entityType = AuditEntityType.EVENT,
            entityId = lineage.rootId,
            action = AuditAction.UPDATE,
            before = null,
            after = "{\"seriesRoot\":\"${lineage.rootId}\",\"mode\":\"${input.mode.name}\",\"created\":${created.size}}",
        )
        return EventSeriesEditResultDto(
            affectedEventCount = created.size,
            affectedRegistrationCount = 0,
            skipped = (skipped + roomBusy).sortedBy { it.startsAt },
            changedEventIds = created.map { it.toString() },
        )
    }

    private fun requireSeriesDuration(durationMinutes: Int) {
        if (durationMinutes <= 0 || durationMinutes > EventSeriesLimits.MAX_INSTANCE_DURATION_MINUTES) {
            throw BadRequestException(
                "Die Dauer einer Serien-Instanz muss zwischen 1 und ${EventSeriesLimits.MAX_INSTANCE_DURATION_MINUTES} Minuten liegen.",
            )
        }
    }

    // ── V1.9.113 "Online-Teilnahme an Veranstaltungen" ──────────────────────────────────────────────

    override suspend fun joinEventOnline(
        eventId: String,
        guestConsent: ConferenceGuestConsentAcknowledgmentInput?,
    ): EventOnlineJoinResultDto {
        val current = resolveCurrentMember(call)
        requireWithinOnlineRate(limiter = eventOnline.memberJoinRateLimiter, memberId = current.memberId)
        val join = eventOnline.join ?: return EventOnlineJoinResultDto(outcome = EventOnlineOutcome.UNAVAILABLE)
        // An unparsable id answers like any other event the caller may not enter -- never a different error shape.
        val id = runCatching { Uuid.parse(eventId) }.getOrNull() ?: return EventOnlineJoinResultDto(outcome = EventOnlineOutcome.FORBIDDEN)
        // Pre-V1.9.156 clients know no capture consent: a released event answers EventCaptureNoticeRequiredException (the safe side).
        return join.joinMember(
            eventId = id,
            current = current,
            guestConsent = guestConsent,
            captureConsent = null,
            now = ServerClock.nowInstant(),
        )
    }

    override suspend fun joinEventOnlineWithCapture(
        eventId: String,
        guestConsent: ConferenceGuestConsentAcknowledgmentInput?,
        captureConsent: EventCaptureAcknowledgmentInput?,
    ): EventOnlineJoinResultDto {
        val current = resolveCurrentMember(call)
        requireWithinOnlineRate(limiter = eventOnline.memberJoinRateLimiter, memberId = current.memberId)
        val join = eventOnline.join ?: return EventOnlineJoinResultDto(outcome = EventOnlineOutcome.UNAVAILABLE)
        val id = runCatching { Uuid.parse(eventId) }.getOrNull() ?: return EventOnlineJoinResultDto(outcome = EventOnlineOutcome.FORBIDDEN)
        return join.joinMember(
            eventId = id,
            current = current,
            guestConsent = guestConsent,
            captureConsent = captureConsent,
            now = ServerClock.nowInstant(),
        )
    }

    // ── V1.9.156 "Aufzeichnung und Live-Uebertragung in Veranstaltungsraeumen" ──────────────────────

    override suspend fun getEventCaptureState(eventId: String): EventCaptureStateDto {
        val current = resolveCurrentMember(call)
        val isManager = current.role in EVENT_MANAGE_ROLES
        val id = eventId.toEventUuid()
        return transaction {
            val row = EventStore.getEventOrThrow(id)
            // The same visibility rule as getEvent: an unpublished event is for BOARD/ADMIN only, everything else looks like an unknown id.
            if (!isManager && row[EventTable.status] != EventStatus.PUBLISHED) throw NotFoundException("Event $eventId not found")
            captureStateOf(row = row, isManager = isManager)
        }
    }

    override suspend fun setEventCaptureAllowed(
        eventId: String,
        allowed: Boolean,
    ): EventCaptureStateDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        val id = eventId.toEventUuid()
        var changed = false
        val state =
            transaction {
                // FIRST operation: the event row lock. The entry path (EventOnlineJoin) re-reads the release under the same lock, so a release can never be
                // granted between a person's look and their token. Lock order: event row, THEN room row (a start of a recording locks the room row only).
                val row = EventStore.lockEventForUpdate(id) ?: throw NotFoundException("Event $eventId not found")
                if (row[EventTable.captureAllowed] == allowed) return@transaction captureStateOf(row = row, isManager = true)
                if (allowed && !EventCaptureSettingsStore.load().startAllowed()) throw EventCaptureChangeLockedException()
                val (outcome, audit) = applyCaptureAllowedLocked(row = row, allowed = allowed)
                when (outcome) {
                    CaptureApplyOutcome.RUNNING -> throw EventCaptureStillCapturingException()
                    CaptureApplyOutcome.NOT_APPLICABLE ->
                        throw BadRequestException("Recording can only be released for an event with a Lapis video conference")
                    CaptureApplyOutcome.CHANGED -> changed = true
                    CaptureApplyOutcome.UNCHANGED -> Unit
                }
                // AuditLogRecorder.record is the LAST lock-taking operation of the transaction (its deadlock-avoidance contract).
                audit?.let { recordCaptureAudit(actor = current, draft = it) }
                captureStateOf(row = EventStore.getEventOrThrow(id), isManager = true)
            }
        // After the commit, never in a transaction: the people inside are asked right now, not at the next sweep. Best-effort.
        if (changed) EventCaptureLiveBroadcaster.notifyConsentChanged(id)
        return state
    }

    private enum class CaptureApplyOutcome { UNCHANGED, CHANGED, RUNNING, NOT_APPLICABLE }

    private data class CaptureAuditDraft(
        val eventId: Uuid,
        val action: AuditAction,
        val before: String?,
        val after: String,
    )

    private fun recordCaptureAudit(
        actor: CurrentMember,
        draft: CaptureAuditDraft,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.EVENT_CAPTURE,
            entityId = draft.eventId,
            action = draft.action,
            before = draft.before,
            after = draft.after,
        )
    }

    private fun lockConferenceRoom(roomId: Uuid) {
        ConferenceRoomTable
            .selectAll()
            .where { ConferenceRoomTable.id eq roomId }
            .forUpdate()
            .singleOrNull()
    }

    /**
     * The ONE writer of `event.capture_allowed` after creation (single event and series). [row] is locked by the caller, which has also checked the
     * instance switch for `allowed = true`. Returns the audit draft; the caller writes it LAST.
     *
     * V1.9.280: switching ON works at any time (also after the start: the people inside are asked in the room). Switching OFF is refused only
     * while a recording / stream runs. The room row is locked too, so this serializes against a concurrent start (which locks the room row and
     * reads the release): either the start commits first and this is refused, or this commits first and the start is refused.
     */
    private fun applyCaptureAllowedLocked(
        row: ResultRow,
        allowed: Boolean,
    ): Pair<CaptureApplyOutcome, CaptureAuditDraft?> {
        val id = row[EventTable.id]
        if (row[EventTable.captureAllowed] == allowed) return CaptureApplyOutcome.UNCHANGED to null
        if (allowed && row[EventTable.onlineKind] != EventOnlineKind.LAPIS_CONFERENCE) return CaptureApplyOutcome.NOT_APPLICABLE to null
        val roomId = EventCaptureLock.roomIdOf(id)
        if (roomId != null) {
            lockConferenceRoom(roomId)
            if (!allowed && EventCaptureLock.isCapturing(roomId)) return CaptureApplyOutcome.RUNNING to null
        }
        // Read under the locks, for the audit entry only (counters and flags -- no names).
        val afterStart = EventCaptureLock.isActive(eventRow = row, now = ServerClock.nowInstant(), orgZone = OrganizationTimeZone.current())
        EventTable.update({ EventTable.id eq id }) { it[captureAllowed] = allowed }
        return CaptureApplyOutcome.CHANGED to
            CaptureAuditDraft(
                eventId = id,
                action = AuditAction.UPDATE,
                before = "{\"eventId\":\"$id\",\"captureAllowed\":${!allowed}}",
                after = "{\"eventId\":\"$id\",\"captureAllowed\":$allowed,\"afterStart\":$afterStart}",
            )
    }

    override suspend fun acknowledgeEventCaptureInRoom(
        eventId: String,
        consent: EventCaptureAcknowledgmentInput,
    ): EventCaptureStateDto {
        val current = resolveCurrentMember(call)
        // Throttled like the join (same budget); a refusal is the generic "server busy", not a conflict.
        if (!eventOnline.memberJoinRateLimiter.checkAndRecord("member:${current.memberId}")) throw ServiceBusyException()
        val id = eventId.toEventUuid()
        val state =
            transaction {
                // The same first lock as the join and the switch: event row first. A refused text (none published / outdated) is thrown before anything is written.
                val row = EventStore.lockEventForUpdate(id) ?: throw ForbiddenException(EVENT_ROOM_UNSUPPORTED)
                val roomId = EventCaptureLock.liveRoomId(id) ?: throw ForbiddenException(EVENT_ROOM_UNSUPPORTED)
                if (!EventCaptureLock.hasOpenParticipation(roomId = roomId, memberId = current.memberId)) {
                    throw ForbiddenException(EVENT_ROOM_UNSUPPORTED)
                }
                val text = EventCaptureRequirement.requireConsent(consent)
                // Released meanwhile switched off again: nothing to acknowledge, nothing is written.
                if (EventCaptureRequirement.applies(row)) {
                    EventCaptureAcknowledgments.recordMember(
                        eventId = id,
                        memberId = current.memberId,
                        consentVersion = text.versionLabel,
                        consentSha256 = text.sha256,
                        today = OrganizationTimeZone.today(),
                    )
                }
                captureStateOf(row = row, isManager = current.role in EVENT_MANAGE_ROLES)
            }
        EventCaptureLiveBroadcaster.notifyConsentChanged(id)
        return state
    }

    /** The capture state of [row] for a caller; inside a transaction. Reads only -- never locks. */
    private fun captureStateOf(
        row: ResultRow,
        isManager: Boolean,
    ): EventCaptureStateDto {
        val settings = EventCaptureSettingsStore.load()
        val allowed = row[EventTable.captureAllowed]
        val noticeRequired = EventCaptureRequirement.applies(row)
        val eventId = row[EventTable.id]
        val roomId = EventCaptureLock.roomIdOf(eventId)
        val lock =
            when {
                !isManager -> EventCaptureChangeLock.NOT_PRIVILEGED
                !settings.startAllowed() -> EventCaptureChangeLock.INSTANCE_OFF
                // V1.9.280: the only thing that locks the release of one event is a running recording / stream (and only against switching it OFF).
                roomId != null && EventCaptureLock.isCapturing(roomId) -> EventCaptureChangeLock.CAPTURE_RUNNING
                else -> EventCaptureChangeLock.NONE
            }
        val roomOpen =
            EventCaptureLock.isActive(eventRow = row, now = ServerClock.nowInstant(), orgZone = OrganizationTimeZone.current())
        return EventCaptureStateDto(
            instanceEnabled = settings.startAllowed(),
            allowed = allowed,
            noticeRequired = noticeRequired,
            changeLock = lock,
            mayChange = lock == EventCaptureChangeLock.NONE,
            notice = if (noticeRequired) EventCaptureRequirement.noticeDto() else null,
            roomOpen = roomOpen,
        )
    }

    override suspend fun listEventGuests(eventId: String): List<EventGuestParticipantDto> {
        val current = resolveCurrentMember(call)
        requireWithinOnlineRate(limiter = eventOnline.adminRateLimiter, memberId = current.memberId)
        val id = eventId.toEventUuid()
        transaction { EventOnlineJoin.requireEventModerator(eventRow = EventStore.getEventOrNull(id), current = current) }
        val join = eventOnline.join ?: return emptyList()
        return join.listGuests(id)
    }

    override suspend fun removeEventGuest(
        eventId: String,
        identity: String,
    ) {
        val current = resolveCurrentMember(call)
        requireWithinOnlineRate(limiter = eventOnline.adminRateLimiter, memberId = current.memberId)
        val id = eventId.toEventUuid()
        transaction { EventOnlineJoin.requireEventModerator(eventRow = EventStore.getEventOrNull(id), current = current) }
        val join = eventOnline.join ?: return
        join.removeGuest(eventId = id, identity = identity)
    }

    override suspend fun listEncounterSpacesForEvents(): List<EventEncounterSpaceOptionDto> {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_MANAGE_ROLES)
        requireWithinRate(current.memberId)
        return transaction {
            EncounterSpaceTable
                .selectAll()
                .where { EncounterSpaceTable.archivedAt.isNull() }
                .orderBy(EncounterSpaceTable.title)
                .limit(MAX_ENCOUNTER_SPACE_OPTIONS)
                .map { row ->
                    EventEncounterSpaceOptionDto(
                        id = row[EncounterSpaceTable.id].toString(),
                        title = row[EncounterSpaceTable.title],
                        membersOnly = row[EncounterSpaceTable.guestPolicy] == "MEMBERS_ONLY",
                    )
                }
        }
    }

    private fun requireWithinOnlineRate(
        limiter: FederationInboxRateLimiter,
        memberId: Uuid,
    ) {
        if (!limiter.checkAndRecord("member:$memberId")) throw ConflictException("Zu viele Anfragen -- bitte später erneut versuchen.")
    }

    private data class SeriesCancelOutcome(
        val dto: EventSeriesEditResultDto,
        val notices: List<EventSeriesMaterializer.SeriesCancellationNotice>,
        val eventTitle: String,
        val affectedEventIds: List<Uuid>,
        val freedCoverIds: Set<Uuid>,
    )

    /**
     * V1.9.113 -- a Lapis online kind (conference or encounter entry) needs conferencing on THIS server: without it nobody could ever
     * join, so the event would silently promise something it cannot deliver.
     */
    private fun requireLapisOnlineAvailable(kind: EventOnlineKind) {
        if (EventPolicy.isLapisOnline(kind) && !eventOnline.conferencesEnabled) {
            throw BadRequestException(
                "Videokonferenzen sind auf diesem Server nicht eingerichtet -- eine Online-Teilnahme über Lapis ist derzeit nicht möglich.",
            )
        }
    }

    /**
     * V1.9.113 -- the encounter space an event of kind LAPIS_ENCOUNTER points to: must exist and not be archived. A space that is
     * unchanged from [existing] is not re-checked, so an old event can still be edited after its space was archived. Runs inside a transaction.
     */
    private fun resolveEncounterSpace(
        input: EventInput,
        existing: ResultRow?,
    ): Uuid? {
        if (input.onlineKind != EventOnlineKind.LAPIS_ENCOUNTER) return null
        val spaceId = Uuid.parse(checkNotNull(input.encounterSpaceId))
        if (existing != null && existing[EventTable.encounterSpaceId] == spaceId) return spaceId
        requireUsableEncounterSpace(spaceId)
        return spaceId
    }

    private fun requireUsableEncounterSpace(spaceId: Uuid?) {
        val usable =
            spaceId != null &&
                EncounterSpaceTable
                    .selectAll()
                    .where { EncounterSpaceTable.id eq spaceId }
                    .singleOrNull()
                    ?.let { it[EncounterSpaceTable.archivedAt] == null } == true
        if (!usable) throw BadRequestException("Der ausgewählte Begegnungsraum existiert nicht oder ist archiviert.")
    }

    /**
     * V1.9.356 -- an extension creates NEW events from the template row, so the online guards of a creation apply: the Lapis kinds need
     * conferencing on this server, an encounter entry needs a space that still exists and is not archived. Runs inside a transaction.
     */
    private fun requireExtensionTemplateUsable(template: ResultRow) {
        val kind = template[EventTable.onlineKind]
        requireLapisOnlineAvailable(kind = kind)
        if (kind == EventOnlineKind.LAPIS_ENCOUNTER) requireUsableEncounterSpace(template[EventTable.encounterSpaceId])
    }

    /** Ends the conferences of cancelled events; a failure never fails the cancellation (the poller ends them at the latest after the window). */
    private suspend fun endConferencesBestEffort(eventIds: List<Uuid>) {
        val provisioner = eventOnline.provisioner ?: return
        eventIds.forEach { eventId ->
            try {
                provisioner.endNow(eventId = eventId, now = ServerClock.nowInstant())
            } catch (t: Exception) {
                logger.warn { "Event conference could not be ended right away (${t::class.simpleName}) -- the poller will end it" }
            }
        }
    }

    /**
     * The full result of [computeSeriesImpact]: the impact DTO plus everything a caller needs to
     * carry out the actual edit/cancel -- [seriesId] and [title], both read from the SAME locked row
     * [computeSeriesImpact] already fetched, so a caller never needs (and must never perform) a
     * second, separate, unlocked re-read of the event row to get at them (see [computeSeriesImpact]
     * KDoc for why that second read used to be a real TOCTOU gap).
     */
    private data class SeriesImpactComputation(
        val impact: EventSeriesImpactDto,
        val scopePlan: EventSeriesScopeEngine.ScopePlan,
        val seriesId: Uuid,
        val title: String,
        /** V1.9.356 -- the rows of the whole line in scope (all locked). */
        val rows: List<ResultRow>,
    )

    /**
     * Shared helper: locates [id]'s series + resolves [EventSeriesScopeEngine.plan] for [scope] --
     * used by [impactOfSeriesEdit]/[updateSeriesEvent]/[cancelSeriesEvent] so the impact numbers are
     * ALWAYS server-recomputed, never trusted from a prior client-visible call (TOCTOU safety). Must
     * run inside an open transaction.
     *
     * Review MAJOR fix (Runde 1): this used to read the `event` row via the unlocked
     * [EventStore.getEventOrThrow], and every caller then performed a SECOND, separately unlocked
     * [EventStore.getEventOrThrow] of the very same row to obtain `seriesId` (and, for
     * [cancelSeriesEvent], `title`) for the subsequent [EventSeriesMaterializer.applyEdit]/
     * [EventSeriesMaterializer.deleteOrCancel] call. Between those two reads, nothing prevented a
     * concurrent transaction (e.g. another admin's [EventSeriesEditScope.FOLLOWING] split on an
     * earlier occurrence of the SAME series, which re-points `event.series_id` for every occurrence
     * from [targetOriginalStart] onward via [EventStore.repointSeriesId]) from committing a change to
     * this very row's `series_id` in that window.
     *
     * Review MINOR fix (Runde 2, lock-ordering/deadlock): the Runde-1 fix closed that window by
     * taking [EventStore.lockEventForUpdate] on the CLICKED row alone, ONCE, right here, before the
     * caller ever reaches [EventSeriesMaterializer.applyEdit]/[EventSeriesMaterializer.deleteOrCancel]
     * -- but those two lock every AFFECTED row (which always includes the clicked one, see
     * [EventSeriesScopeEngine.plan]'s KDoc) in a SEPARATE, later pass in ascending-UUID order
     * ("deadlock avoidance for concurrent series edits", see their own KDoc). Locking the clicked row
     * here FIRST, independently of where it falls in that ascending order, broke the series' single
     * global lock order whenever the clicked row was not itself the lowest UUID of the affected set:
     * two admins editing overlapping occurrences of the same series (e.g. admin 1 on occurrence C,
     * admin 2 on occurrence A, with A < C) could each hold their own clicked-row lock while waiting
     * on the other's -- a genuine `deadlock detected` from Postgres, surfaced to one admin as an
     * unexpected failure.
     *
     * Fixed by locking the ENTIRE affected set -- including the clicked row -- in exactly ONE
     * ascending-UUID pass, here, matching [EventSeriesMaterializer.applyEdit]/`.deleteOrCancel`'s own
     * discipline (their subsequent per-row [EventStore.lockEventForUpdate] calls become harmless
     * re-locks of a row this transaction already holds). Since the affected set depends on data
     * ([EventSeriesScopeEngine.plan]'s output) read BEFORE any lock is held, this re-checks the
     * clicked row under lock afterwards and retries the whole computation (bounded) if a concurrent
     * commit changed it in the meantime -- the same TOCTOU guarantee as before, just without
     * re-introducing an out-of-order lock.
     */
    private fun computeSeriesImpact(
        id: Uuid,
        scope: EventSeriesEditScope,
        wallNow: LocalDateTime,
    ): SeriesImpactComputation {
        repeat(MAX_SERIES_IMPACT_LOCK_ATTEMPTS) {
            val snapshot = EventStore.getEventOrThrow(id)
            val seriesId = snapshot[EventTable.seriesId] ?: throw ConflictException("Dieser Termin gehört zu keiner Serie.")
            if (snapshot[EventTable.seriesDetached]) {
                throw ConflictException("Dieser Termin wurde bereits aus der Serie gelöst.")
            }
            val originalStart =
                snapshot[EventTable.seriesOriginalStart] ?: throw ConflictException("Serien-Termin ohne series_original_start.")
            // V1.9.356: the LINE is locked first (global lock order, see EventSeriesLineage), then every event row in one ascending pass.
            val lineage = EventSeriesLineage.lockLineage(seriesId)
            val underLineLock = EventStore.getEventOrThrow(id)
            if (underLineLock[EventTable.seriesId] != seriesId) return@repeat
            val segment = lineage.segment(seriesId)
            val scopePlan =
                EventSeriesScopeEngine.plan(
                    scope = scope,
                    rrule = segment.rrule,
                    dtstart = segment.dtstart,
                    zone = seriesZone,
                    targetOriginalStart = originalStart,
                    extraDates = segment.extraDates,
                )
            val unlocked = EventSeriesLineage.rowsInScope(lineage = lineage, clicked = underLineLock, scope = scope)
            // Single ascending-UUID lock pass over the WHOLE affected set (clicked row included) --
            // see KDoc above for why the clicked row must never be locked separately/first.
            (unlocked.map { it[EventTable.id] } + id).distinct().sortedBy { it.toString() }.forEach { EventStore.lockEventForUpdate(it) }

            // Re-check the clicked row UNDER LOCK: a concurrent transaction may have committed a
            // `repointSeriesId`/detach between the unlocked snapshot above and the locks just taken.
            // If so, the scope plan just computed may no longer be valid for the clicked row -- retry
            // from a fresh snapshot instead of handing the caller a plan built against stale data.
            val lockedRow = EventStore.getEventOrThrow(id)
            if (lockedRow[EventTable.seriesId] != seriesId ||
                lockedRow[EventTable.seriesDetached] ||
                lockedRow[EventTable.seriesOriginalStart] != originalStart
            ) {
                return@repeat
            }

            // Fresh values of the (now locked) rows.
            val rows = EventSeriesLineage.rowsInScope(lineage = lineage, clicked = lockedRow, scope = scope)
            val affectedIds = rows.map { it[EventTable.id] }
            return SeriesImpactComputation(
                impact =
                    EventSeriesImpactDto(
                        affectedEventCount = affectedIds.size,
                        affectedRegistrationCount = EventStore.countActiveRegistrationsForEvents(affectedIds),
                        isFirstOccurrence = originalStart == lineage.segment(lineage.rootId).dtstart,
                        ruleChanged = false,
                        skipped =
                            EventSeriesScopeClassifier
                                .classify(rows = rows, scope = scope, wallNow = wallNow, skipPast = false)
                                .skipped,
                    ),
                scopePlan = scopePlan,
                seriesId = seriesId,
                title = lockedRow[EventTable.title],
                rows = rows,
            )
        }
        throw ConflictException(
            "Dieser Serien-Termin wurde zwischenzeitlich von einer anderen Bearbeitung verändert -- bitte erneut versuchen.",
        )
    }

    private fun minutesBetween(
        startsAt: LocalDateTime,
        endsAt: LocalDateTime,
    ): Int {
        val start = startsAt.toJavaLocalDateTime()
        val end = endsAt.toJavaLocalDateTime()
        return java.time.Duration
            .between(start, end)
            .toMinutes()
            .toInt()
    }

    private fun requireWithinSeriesPreviewRate(memberId: Uuid) {
        if (!seriesPreviewRateLimiter.checkAndRecord("member:$memberId")) {
            throw ConflictException("Zu viele Anfragen -- bitte spaeter erneut versuchen.")
        }
    }

    private fun requireWithinRate(memberId: Uuid) {
        if (!writeRateLimiter.checkAndRecord("member:$memberId")) {
            throw ConflictException("Zu viele Anfragen -- bitte spaeter erneut versuchen.")
        }
    }

    private fun requireWithinCheckInRate(memberId: Uuid) {
        if (!checkInRateLimiter.checkAndRecord("member:$memberId")) {
            throw ConflictException("Zu viele Anfragen -- bitte spaeter erneut versuchen.")
        }
    }

    private fun fetchRegistrationDto(registrationId: Uuid): EventRegistrationDto =
        transaction { EventStore.getRegistrationOrThrow(registrationId).toRegistrationDto() }

    /**
     * Welle V1.4.3.6 "Externe Rechnungsstellung" -- see [IEventService.issueEventInvoice] KDoc.
     * Deliberately a THIN bridge: this method contains no new booking logic of its own, it only
     * assembles the same inputs [OpenItemService.createOpenItem] would need and calls straight
     * into [OpenItemPostingBridge.postItemCreation] (the "transaction-free by contract" idiom that
     * bridge's own KDoc documents) from inside ITS own `transaction {}` -- no nested-transaction
     * question arises because [OpenItemPostingBridge] is a plain object with no `transaction {}`
     * of its own, unlike [OpenItemService.createOpenItem] (a full RPC method that opens one).
     */
    override suspend fun issueEventInvoice(input: EventInvoiceRequestDto): EventRegistrationDto {
        val current = resolveCurrentMember(call)
        current.requireRole(*EVENT_INVOICE_ROLES)
        requireWithinRate(current.memberId)
        requireMaxLength(value = input.billingStreet, max = MAX_BILLING_STREET_LENGTH, fieldName = "billingStreet")
        requireMaxLength(value = input.billingPostalCode, max = MAX_BILLING_POSTAL_CODE_LENGTH, fieldName = "billingPostalCode")
        requireMaxLength(value = input.billingCity, max = MAX_BILLING_CITY_LENGTH, fieldName = "billingCity")
        requireMaxLength(value = input.billingCountry, max = MAX_BILLING_COUNTRY_LENGTH, fieldName = "billingCountry")
        if (input.dueInDays <= 0) throw BadRequestException("dueInDays must be positive")
        val registrationId = input.registrationId.toEventUuid()
        val now = DbClock.nowLocalDateTime()

        return transaction {
            val row =
                EventRegistrationTable
                    .selectAll()
                    .where { EventRegistrationTable.id eq registrationId }
                    .forUpdate()
                    .singleOrNull()
                    ?: throw NotFoundException("Event registration $registrationId not found")
            if (row[EventRegistrationTable.status] != EventRegistrationStatus.CONFIRMED) {
                throw ConflictException(
                    "Event registration $registrationId is ${row[EventRegistrationTable.status]}, only CONFIRMED registrations can be invoiced.",
                )
            }
            if (row[EventRegistrationTable.openItemId] != null) {
                throw ConflictException("Event registration $registrationId already has an invoice/open item.")
            }
            val feeAmount = row[EventRegistrationTable.feeAmount]
            if (feeAmount <= BigDecimal.ZERO) {
                throw ConflictException("Event registration $registrationId has feeAmount $feeAmount, nothing to invoice.")
            }

            val settingsRow =
                OrganizationSettingsTable
                    .selectAll()
                    .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
                    .singleOrNull()
            val eventIncomeAccountId =
                settingsRow?.get(OrganizationSettingsTable.eventIncomeAccountId)
                    ?: throw ConflictException(
                        "organization_settings.event_income_account_id is not configured -- cannot issue an event invoice.",
                    )
            val sphere = settingsRow[OrganizationSettingsTable.eventIncomeSphere]

            val memberId = row[EventRegistrationTable.memberId]
            val counterpartyName =
                (memberId?.let { EventStore.memberDisplayNameOrNull(it) } ?: row[EventRegistrationTable.guestName])
                    ?: "Unbekannt"

            val itemId = Uuid.random()
            val itemDate = OrganizationTimeZone.wallNowOf(now).date
            val dueDate = itemDate.plus(input.dueInDays, DateTimeUnit.DAY)
            val counterpartyKey = CounterpartyKey.of(counterpartyName)
            // Grep-able payment reference, printed on EventInvoicePdfGenerator's "Verwendungszweck"
            // line -- same idea PaymentReferenceAllocator establishes for Beitragsrechnungen, just
            // deterministic from the registration id rather than allocated (no bank-statement-
            // matcher rule exists yet for event invoices this wave).
            val reference = "EVENT-$registrationId"

            OpenItemTable.insert {
                it[id] = itemId
                it[direction] = OpenItemDirection.RECEIVABLE
                it[OpenItemTable.counterpartyName] = counterpartyName
                it[OpenItemTable.counterpartyKey] = counterpartyKey
                it[crmContactId] = null
                it[OpenItemTable.reference] = reference
                it[OpenItemTable.itemDate] = itemDate
                it[OpenItemTable.dueDate] = dueDate
                it[amount] = feeAmount
                it[contraAccountId] = eventIncomeAccountId
                it[OpenItemTable.sphere] = sphere
                it[status] = OpenItemStatus.OPEN
                it[note] = "Anmeldegebühr · Event-Registrierung $registrationId (extern in Rechnung gestellt)"
                it[createdByMemberId] = current.memberId
                it[createdAt] = now
            }

            val outcome =
                OpenItemPostingBridge.postItemCreation(
                    itemId = itemId,
                    direction = OpenItemDirection.RECEIVABLE,
                    counterpartyName = counterpartyName,
                    reference = reference,
                    amount = feeAmount,
                    contraAccountId = eventIncomeAccountId,
                    sphere = sphere,
                    itemDate = itemDate,
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                )
            // Review MINOR fix (booking-logic duplication): this used to repeat the same
            // `when (outcome) { Posted -> ...; Failed -> ... }` `OpenItemTable.update` block
            // `OpenItemService.createOpenItem` already has -- now both share
            // [applyOpenItemPostingOutcome] (see that function's own KDoc).
            applyOpenItemPostingOutcome(itemId = itemId, outcome = outcome)

            AuditLogRecorder.record(
                actorMemberId = current.memberId,
                actorRole = current.role,
                entityType = AuditEntityType.OPEN_ITEM,
                entityId = itemId,
                action = AuditAction.CREATE,
                before = null,
                after =
                    Json.encodeToString(
                        OpenItemSnapshot.serializer(),
                        OpenItemSnapshot(
                            openItemId = itemId.toString(),
                            direction = OpenItemDirection.RECEIVABLE,
                            counterpartyKey = counterpartyKey,
                            status = OpenItemStatus.OPEN,
                            amount = feeAmount,
                            creationJournalEntryId = (outcome as? OpenItemPostingOutcome.Posted)?.journalEntryId?.toString(),
                            creationPostingError = (outcome as? OpenItemPostingOutcome.Failed)?.reason,
                        ),
                    ),
            )

            EventRegistrationTable.update({ EventRegistrationTable.id eq registrationId }) {
                it[billingStreet] = input.billingStreet?.trim()?.takeIf { s -> s.isNotBlank() }
                it[billingPostalCode] = input.billingPostalCode?.trim()?.takeIf { s -> s.isNotBlank() }
                it[billingCity] = input.billingCity?.trim()?.takeIf { s -> s.isNotBlank() }
                it[billingCountry] = input.billingCountry?.trim()?.takeIf { s -> s.isNotBlank() }
                it[openItemId] = itemId
                it[invoiceIssuedAt] = now
                it[invoiceIssuedBy] = current.memberId
            }

            EventStore.getRegistrationOrThrow(registrationId).toRegistrationDto()
        }
    }

    /** A cancellation-notice recipient, already resolved to a plain value INSIDE the triggering transaction -- see `cancelEvent`'s own KDoc comment for why this indirection exists at all (CRITICAL review fix). */
    private data class EventCancellationNotice(
        val to: String,
        val recipientName: String,
    )

    /**
     * One cancellation notice per registrant. A cancellation can reach hundreds of people at once, so the whole batch goes through
     * [MailDispatcher.enqueueAll] (ONE transaction straight into the durable outbox -- the 256-slot hand-off channel would drop the
     * overflow). Safe here: the caller is an authenticated BOARD/ADMIN, there is no timing side channel to protect. Purpose
     * `event-cancelled` draws from the BULK budget lane, so a big cancellation can never starve a password-reset mail of the reserve.
     */
    private suspend fun mailEventCancelledAll(
        notices: List<EventCancellationNotice>,
        eventTitle: String,
        reason: String,
    ) {
        if (notices.isEmpty()) return
        // V1.9.335 -- one language per dispatch (read once, not per recipient); the reason is board free text, never translated.
        val language = mailLang()
        // The cancellation is already committed: a failing outbox write must not turn it into an RPC error (a retry would fail, the
        // event being cancelled already). Log and carry on, like `offer()` does.
        try {
            mailDispatcher.enqueueAll(
                notices.map { notice ->
                    val mail =
                        EventMailTemplates.eventCancelled(
                            eventTitle = eventTitle,
                            recipientName = notice.recipientName,
                            reason = reason,
                            language = language,
                        )
                    OutboundMail(
                        to = notice.to,
                        subject = mail.subject,
                        plainTextBody = mail.plainText,
                        htmlBody = mail.html,
                        purpose = "event-cancelled",
                    )
                },
            )
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            logger.error { "Event cancellation mails could not be queued (${t::class.simpleName}): ${notices.size} notice(s) lost" }
        }
    }
}

/**
 * V1.9.227: adds the Sitzung link to the event page's DTO, for BOARD/ADMIN and the officers of that Sitzung's committee only (the member view
 * of events shows nothing of it). Never part of a public output.
 */
private fun EventDto.withLinkedMeeting(
    row: ResultRow,
    current: CurrentMember,
    now: LocalDateTime,
): EventDto {
    if (row[EventTable.meetingId] == null) return this
    val ref =
        MeetingEventLinkStore.linkedMeetingRef(eventRow = row, caller = current, wallNow = OrganizationTimeZone.wallNowOf(now))
            ?: return this
    return copy(linkedMeeting = ref)
}

private fun String.toEventUuid(): Uuid = runCatching { Uuid.parse(this) }.getOrElse { throw NotFoundException("Invalid id: $this") }

private fun ResultRow.toEventDto(
    now: LocalDateTime,
    memberId: Uuid,
    baseUrl: String,
): EventDto {
    val id = this[EventTable.id]
    val capacity = this[EventTable.capacity]
    val occupied = EventStore.countOccupied(eventId = id, now = now)
    val waitlistCount = EventStore.countWaitlisted(id)
    val full = capacity != null && occupied >= capacity
    val feeEditable = !EventStore.hasNonInactiveRegistration(id)
    val ownStatus = EventStore.findOwnActiveRegistration(eventId = id, memberId = memberId)?.get(EventRegistrationTable.status)

    // V1.9.35: ownPaid/ownRefundMarkedAt come from the caller's NEWEST registration of any status
    // (the active-only lookup above stays the source of ownRegistrationStatus). At most two extra
    // queries per row -- listEvents caps managers at 200 rows; a bundled helper would be a later step.
    val ownLatest = EventStore.findOwnLatestRegistration(eventId = id, memberId = memberId)
    val ownPaidAmount = ownLatest?.let { EventRefunds.paidAmount(it[EventRegistrationTable.id]) }
    val status = this[EventTable.status]
    val visibility = this[EventTable.visibility]
    val slug = this[EventTable.slug]
    val publicUrl =
        if (visibility == EventVisibility.PUBLIC && status == EventStatus.PUBLISHED) {
            "$baseUrl/veranstaltung/$slug"
        } else {
            null
        }
    val roomId = this[EventTable.roomId]
    val onlineKind = this[EventTable.onlineKind]
    val encounterSpace =
        this[EventTable.encounterSpaceId]?.let { spaceId ->
            EncounterSpaceTable.selectAll().where { EncounterSpaceTable.id eq spaceId }.singleOrNull()
        }
    val seriesId = this[EventTable.seriesId]
    val seriesDetached = this[EventTable.seriesDetached]
    val seriesRuleSummary =
        if (seriesId != null && !seriesDetached) {
            EventStore.getSeriesOrNull(seriesId)?.let { seriesRow ->
                runCatching {
                    val parsed = RecurrenceRuleBuilder.parseWhitelisted(seriesRow[EventSeriesTable.rrule])
                    RecurrenceSentence.frequencyOnly(parsed)
                }.getOrNull()
            }
        } else {
            null
        }
    return EventDto(
        id = id.toString(),
        slug = slug,
        title = this[EventTable.title],
        description = this[EventTable.description],
        locationText = this[EventTable.locationText],
        onlineUrl = this[EventTable.onlineUrl],
        startsAt = this[EventTable.startsAt],
        endsAt = this[EventTable.endsAt],
        capacity = capacity,
        feeAmount = this[EventTable.feeAmount],
        feeCurrency = this[EventTable.feeCurrency],
        status = status,
        visibility = visibility,
        registrationClosesAt = this[EventTable.registrationClosesAt],
        occupiedSeats = occupied,
        waitlistCount = waitlistCount,
        full = full,
        feeEditable = feeEditable,
        ownRegistrationStatus = ownStatus,
        publicUrl = publicUrl,
        roomId = roomId?.toString(),
        roomName = EventRoomStore.roomNameOrNull(roomId),
        coverImageUrl = EventCoverPolicy.coverImageUrl(baseUrl = baseUrl, slug = slug, coverImageId = this[EventTable.coverImageId]),
        summary = this[EventTable.summary],
        coverImageAlt = this[EventTable.coverImageAlt],
        onlineUrlPublic = this[EventTable.onlineUrlPublic],
        imported = this[EventTable.imported],
        onlineKind = onlineKind,
        captureAllowed = this[EventTable.captureAllowed],
        translationConsent = this[EventTable.translationConsent],
        encounterSpaceId = encounterSpace?.get(EncounterSpaceTable.id)?.toString(),
        encounterSpaceTitle = encounterSpace?.get(EncounterSpaceTable.title),
        encounterSpaceMembersOnly = encounterSpace?.get(EncounterSpaceTable.guestPolicy) == "MEMBERS_ONLY",
        onlineWindowOpensAt =
            if (EventPolicy.isLapisOnline(onlineKind)) {
                EventOnlineWindow.wallOpensAt(startsAt = this[EventTable.startsAt], orgZone = OrganizationTimeZone.current())
            } else {
                null
            },
        onlineWindowClosesAt =
            if (EventPolicy.isLapisOnline(onlineKind)) {
                EventOnlineWindow.wallClosesAt(endsAt = this[EventTable.endsAt], orgZone = OrganizationTimeZone.current())
            } else {
                null
            },
        seriesId = seriesId?.toString(),
        seriesDetached = seriesDetached,
        seriesRuleSummary = seriesRuleSummary,
        ownPaid = ownPaidAmount != null,
        ownRefundMarkedAt = ownLatest?.get(EventRegistrationTable.refundMarkedAt),
        ownPaidAmount = ownPaidAmount,
    )
}

private const val MAX_OVERVIEW_ROWS = 2000

private fun overviewRank(status: EventRegistrationStatus): Int =
    when (status) {
        EventRegistrationStatus.CONFIRMED, EventRegistrationStatus.PENDING_PAYMENT -> 0
        EventRegistrationStatus.WAITLISTED -> 1
        else -> 2
    }

/** V1.9.204 -- the overview row: effective status, payment state and (only here) the registrant message. */
private fun ResultRow.toOverviewRegistrationDto(now: LocalDateTime): EventRegistrationDto {
    val base = toRegistrationDto()
    val effective = EventRegistrationView.effectiveStatus(row = this, now = now)
    val paymentState = EventRegistrationView.paymentState(this)
    return base.copy(status = effective, message = this[EventRegistrationTable.message], paymentState = paymentState)
}

private fun ResultRow.toRegistrationDto(): EventRegistrationDto {
    val id = this[EventRegistrationTable.id]
    val memberId = this[EventRegistrationTable.memberId]
    val (paymentTransactionId, journalEntryId) = EventStore.findPaymentInfo(id)
    val checkedInBy = this[EventRegistrationTable.checkedInBy]
    val invoiceIssuedBy = this[EventRegistrationTable.invoiceIssuedBy]
    return EventRegistrationDto(
        id = id.toString(),
        eventId = this[EventRegistrationTable.eventId].toString(),
        memberId = memberId?.toString(),
        memberDisplayName = memberId?.let { EventStore.memberDisplayNameOrNull(it) },
        guestName = this[EventRegistrationTable.guestName],
        guestEmail = this[EventRegistrationTable.guestEmail],
        status = this[EventRegistrationTable.status],
        feeAmount = this[EventRegistrationTable.feeAmount],
        waitlistPosition = this[EventRegistrationTable.waitlistPosition],
        registeredAt = this[EventRegistrationTable.registeredAt],
        paymentTransactionId = paymentTransactionId?.toString(),
        journalEntryId = journalEntryId?.toString(),
        ticketIssuedAt = this[EventRegistrationTable.ticketIssuedAt],
        checkedInAt = this[EventRegistrationTable.checkedInAt],
        checkedInByDisplayName = checkedInBy?.let { EventStore.memberDisplayNameOrNull(it) },
        billingStreet = this[EventRegistrationTable.billingStreet],
        billingPostalCode = this[EventRegistrationTable.billingPostalCode],
        billingCity = this[EventRegistrationTable.billingCity],
        billingCountry = this[EventRegistrationTable.billingCountry],
        openItemId = this[EventRegistrationTable.openItemId]?.toString(),
        invoiceIssuedAt = this[EventRegistrationTable.invoiceIssuedAt],
        invoiceIssuedByDisplayName = invoiceIssuedBy?.let { EventStore.memberDisplayNameOrNull(it) },
    )
}
