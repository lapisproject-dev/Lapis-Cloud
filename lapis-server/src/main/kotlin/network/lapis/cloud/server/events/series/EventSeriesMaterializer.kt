package network.lapis.cloud.server.events.series

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.generated.EventRegistrationTable
import network.lapis.cloud.server.db.generated.EventSeriesTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.events.EventCaptureDefaults
import network.lapis.cloud.server.events.EventCoverReferences
import network.lapis.cloud.server.events.EventOnlineLifecycle
import network.lapis.cloud.server.events.EventPolicy
import network.lapis.cloud.server.events.EventRoomCollisionGuard
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.translation.ContentTranslationStore
import network.lapis.cloud.server.translation.EventTranslationConsent
import network.lapis.cloud.server.translation.EventTranslationSource
import network.lapis.cloud.server.translation.TranslatableContentType
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.EventInput
import network.lapis.cloud.shared.domain.EventOnlineKind
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.domain.EventStatus
import network.lapis.cloud.shared.domain.EventVisibility
import network.lapis.cloud.shared.domain.SeriesSkipReason
import network.lapis.cloud.shared.domain.SeriesSkippedOccurrenceDto
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.ResultRow
import java.math.BigDecimal
import java.time.Duration
import java.time.ZoneId
import kotlin.uuid.Uuid

/**
 * Dritte und letzte Folgewelle "Wiederkehrende Veranstaltungen" -- the bridge between the pure
 * fachlogik [RecurrenceExpander]/[EventSeriesScopeEngine] (no DB access) and [EventStore]'s
 * persistence layer. Unlike [RecurrenceRuleBuilder]/[RecurrenceExpander]/[EventSeriesScopeEngine],
 * this object DOES touch the DB -- same posture `network.lapis.cloud.server.events
 * .EventRegistrationSubmission` already establishes for a fachlogik object that orchestrates
 * `*Store` calls. Every function here must run inside an already-open `transaction {}` (opened by
 * the caller, `EventService`) -- this object never opens its own, same discipline every `*Store`
 * in this codebase requires of its callers.
 *
 * **Entscheidung F3 (Serie veröffentlichen)**: eine neu angelegte Serie materialisiert JEDE Instanz
 * direkt als [EventStatus.PUBLISHED] (nicht `DRAFT` + einzelnes manuelles Veröffentlichen pro
 * Instanz) -- ein manueller Publish-Klick pro Instanz wäre bei bis zu 104 Terminen unzumutbar. Der
 * BOARD/ADMIN prüft die Vorlage VOR dem Absenden (Live-Vorschau via `previewSeries`), nicht danach
 * pro Instanz.
 *
 * **Entscheidung F2 (Raumkollision)**: alles-oder-nichts, wie beim bestehenden Einzel-Event-Pfad
 * ([EventRoomCollisionGuard] wird für JEDE Instanz aufgerufen, innerhalb derselben Transaktion --
 * die erste Kollision wirft, die gesamte Serienanlage rollt zurück). Kein Teil-Erfolg.
 *
 * **Entscheidung 3 (Hart-Löschen-Gate)**: [deleteOrCancel] löscht eine Instanz nur hart, wenn
 * [EventStore.countAllRegistrationsForEvents] für sie `0` ist -- ALLE Registrierungszeilen jeden
 * Status, nicht nur aktive (`fk_event_registration_event` hat kein `ON DELETE CASCADE`).
 */
internal object EventSeriesMaterializer {
    /**
     * Expandiert [rrule]/[dtstart] und inseriert je Occurrence eine `event`-Zeile mit
     * `series_id`/`series_original_start` gesetzt. Prüft Raumkollision PRO Instanz (falls
     * `template.roomId != null`) -- alles-oder-nichts (Entscheidung F2). Läuft komplett innerhalb
     * der Caller-Transaktion; wirft [ConflictException]/[network.lapis.cloud.shared.rpc
     * .BadRequestException] wie jeder andere Guard in dieser Codebase.
     */
    fun materialize(
        seriesId: Uuid,
        rrule: String,
        dtstart: LocalDateTime,
        zone: ZoneId,
        durationMinutes: Int,
        template: EventInput,
        createdBy: Uuid,
        now: LocalDateTime,
        // V1.9.280 -- the creator: only then every occurrence gets the default release (EventCaptureDefaults) and its audit entry. `null` (the staging
        // seeds) never releases anything.
        captureActor: CurrentMember? = null,
        // V1.9.356 -- a series may be translatable: the consent of the new form, written per occurrence (before any audit record).
        translationConsentActor: CurrentMember? = null,
    ): List<Uuid> {
        val starts = RecurrenceExpander.expand(rrule = rrule, dtstart = dtstart, zone = zone)
        val released =
            captureActor != null && EventCaptureDefaults.resolve(explicit = template.captureAllowed, onlineKind = template.onlineKind)
        val offset = registrationOffset(registrationClosesAt = template.registrationClosesAt, startsAt = template.startsAt)
        val roomId = template.roomId?.let { Uuid.parse(it) }
        val ids = mutableListOf<Uuid>()
        for (occurrenceStart in starts) {
            val occurrenceEnd = occurrenceStart.plusMinutesKt(durationMinutes)
            if (roomId != null) {
                EventRoomCollisionGuard.assertNoOverlap(
                    roomId = roomId,
                    startsAt = occurrenceStart,
                    endsAt = occurrenceEnd,
                    excludingEventId = null,
                )
            }
            ids +=
                insertOccurrence(
                    seriesId = seriesId,
                    start = occurrenceStart,
                    durationMinutes = durationMinutes,
                    template =
                        EventTemplate(
                            title = template.title.trim(),
                            description = template.description.trim(),
                            locationText = template.locationText?.trim()?.takeIf { it.isNotBlank() },
                            onlineUrl = template.onlineUrl?.trim()?.takeIf { it.isNotBlank() },
                            capacity = template.capacity,
                            feeAmount = template.feeAmount,
                            feeCurrency = template.feeCurrency,
                            visibility = template.visibility,
                            registrationOffsetMinutes = offset,
                            roomId = roomId,
                            status = EventStatus.PUBLISHED,
                            summary = EventPolicy.normalizedSummary(template.summary),
                            coverImageAlt = EventPolicy.normalizedCoverImageAlt(template.coverImageAlt),
                            coverImageId = null,
                            onlineUrlPublic = template.onlineUrlPublic,
                            onlineKind = template.onlineKind,
                            encounterSpaceId = template.encounterSpaceId?.let { Uuid.parse(it) },
                            captureAllowed = released,
                            translationConsent = template.translationConsent == true,
                        ),
                    createdBy = createdBy,
                    now = now,
                )
        }
        // Consent first, audit records last (AuditLogRecorder.record is the last lock-taking operation of the transaction).
        if (template.translationConsent == true && translationConsentActor != null) {
            ids.forEach { EventTranslationConsent.set(eventId = it, consent = true, actorId = translationConsentActor.memberId, now = now) }
            ids.forEach { auditTranslationConsent(actor = translationConsentActor, eventId = it, before = false, after = true) }
        }
        if (released && captureActor != null) {
            ids.forEach { EventCaptureDefaults.auditCreated(eventId = it, actor = captureActor, explicit = template.captureAllowed) }
        }
        return ids
    }

    /** V1.9.356 -- everything a series extension copies from its template occurrence (never registrations; a fresh slug per date). */
    data class EventTemplate(
        val title: String,
        val description: String,
        val locationText: String?,
        val onlineUrl: String?,
        val capacity: Int?,
        val feeAmount: BigDecimal,
        val feeCurrency: String,
        val visibility: EventVisibility,
        /** Registration deadline as the distance to each occurrence's start (never an absolute instant). */
        val registrationOffsetMinutes: Long?,
        val roomId: Uuid?,
        val status: EventStatus,
        val summary: String?,
        val coverImageAlt: String?,
        val coverImageId: Uuid?,
        val onlineUrlPublic: Boolean,
        val onlineKind: EventOnlineKind,
        val encounterSpaceId: Uuid?,
        val captureAllowed: Boolean,
        val translationConsent: Boolean,
    )

    /**
     * V1.9.356 -- inserts one occurrence per entry of [starts] (the caller has checked room collisions and limits). Consent is written with
     * [EventTranslationConsent] and copies the translations of [templateEventId] with identical texts. NO audit record here: the caller writes
     * them last.
     */
    fun materializeAt(
        seriesId: Uuid,
        starts: List<LocalDateTime>,
        durationMinutes: Int,
        template: EventTemplate,
        templateEventId: Uuid,
        createdBy: Uuid,
        now: LocalDateTime,
    ): List<Uuid> {
        val ids =
            starts.map {
                insertOccurrence(
                    seriesId = seriesId,
                    start = it,
                    durationMinutes = durationMinutes,
                    template = template,
                    createdBy = createdBy,
                    now = now,
                )
            }
        if (template.translationConsent) {
            ids.forEach { id ->
                EventTranslationConsent.set(eventId = id, consent = true, actorId = createdBy, now = now)
                ContentTranslationStore.copyMatching(
                    type = TranslatableContentType.EVENT,
                    fromId = templateEventId,
                    toId = id,
                    hashes =
                        EventTranslationSource.hashes(
                            title = template.title,
                            summary = template.summary,
                            description = template.description,
                            coverImageAlt = template.coverImageAlt,
                        ),
                )
            }
        }
        return ids
    }

    private fun insertOccurrence(
        seriesId: Uuid,
        start: LocalDateTime,
        durationMinutes: Int,
        template: EventTemplate,
        createdBy: Uuid,
        now: LocalDateTime,
    ): Uuid {
        val id = Uuid.random()
        val slug = EventPolicy.slugFor(title = template.title) { candidate -> EventStore.slugTaken(slug = candidate, excludingId = null) }
        EventStore.insertEvent(
            id = id,
            slug = slug,
            title = template.title,
            description = template.description,
            locationText = template.locationText,
            onlineUrl = template.onlineUrl,
            startsAt = start,
            endsAt = start.plusMinutesKt(durationMinutes),
            capacity = template.capacity,
            feeAmount = template.feeAmount,
            feeCurrency = template.feeCurrency,
            visibility = template.visibility,
            registrationClosesAt = template.registrationOffsetMinutes?.let { start.plusMinutesKt(it.toInt()) },
            createdAt = now,
            createdBy = createdBy,
            roomId = template.roomId,
            status = template.status,
            seriesId = seriesId,
            seriesOriginalStart = start,
            summary = template.summary,
            coverImageAlt = template.coverImageAlt,
            onlineUrlPublic = template.onlineUrlPublic,
            onlineKind = template.onlineKind,
            encounterSpaceId = template.encounterSpaceId,
            captureAllowed = template.captureAllowed,
            coverImageId = template.coverImageId,
        )
        return id
    }

    private fun auditCaptureWithdrawn(
        actor: CurrentMember,
        eventId: Uuid,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.EVENT_CAPTURE,
            entityId = eventId,
            action = AuditAction.UPDATE,
            before = "{\"eventId\":\"$eventId\",\"captureAllowed\":true}",
            after = "{\"eventId\":\"$eventId\",\"captureAllowed\":false}",
        )
    }

    private fun releasedOf(row: ResultRow): Boolean = row[EventTable.captureAllowed]

    /** The distance of the registration deadline to the start, in wall-clock minutes (negative = before the start). */
    fun registrationOffset(
        registrationClosesAt: LocalDateTime?,
        startsAt: LocalDateTime,
    ): Long? = registrationClosesAt?.let { Duration.between(startsAt.toJavaLocalDateTime(), it.toJavaLocalDateTime()).toMinutes() }

    fun auditTranslationConsent(
        actor: CurrentMember,
        eventId: Uuid,
        before: Boolean,
        after: Boolean,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.EVENT,
            entityId = eventId,
            action = AuditAction.UPDATE,
            before = "{\"eventId\":\"$eventId\",\"translationConsent\":$before}",
            after = "{\"eventId\":\"$eventId\",\"translationConsent\":$after}",
        )
    }

    /** Result of [applyEdit]/[deleteOrCancel] -- the affected `event` ids, for the caller's `EventSeriesEditResultDto`/mail step. */
    data class EditApplyResult(
        val affectedEventIds: List<Uuid>,
        val notices: List<SeriesCancellationNotice> = emptyList(),
        val skipped: List<SeriesSkippedOccurrenceDto> = emptyList(),
        /** V1.9.356 -- cover files of hard-deleted occurrences no row refers to any more; delete after the commit. */
        val freedCoverIds: Set<Uuid> = emptySet(),
    )

    /** A cancellation-notice recipient, resolved to a plain value INSIDE the transaction -- mail is sent by the caller AFTER commit (same idiom `EventService.cancelEvent` establishes). */
    data class SeriesCancellationNotice(
        val to: String,
        val recipientName: String,
    )

    /**
     * Applies a series edit to [rows] (V1.9.356: the rows of the whole LINE in scope; default: this segment's [scopePlan]). The caller holds the
     * line lock and every row lock. The WRITE set is [EventSeriesScopeClassifier.classify] (detached / cancelled occurrences are left alone for
     * FOLLOWING / ALL); a FOLLOWING split re-points the unfiltered MEMBERSHIP set, so no occurrence stays behind on the truncated segment.
     * Never changes `startsAt`; `endsAt` follows the new duration, the registration deadline keeps its distance to each start. Per occurrence:
     * a fee change with an active registration is left out (`FEE_LOCKED`), a room collision skips the whole occurrence (`ROOM_CONFLICT`, THIS
     * still throws), the cover alt text only follows occurrences without a cover or with the same cover as the clicked one. Translation consent and its audit
     * records: consent is written in the loop, all audit records afterwards.
     */
    fun applyEdit(
        scope: EventSeriesEditScope,
        scopePlan: EventSeriesScopeEngine.ScopePlan,
        seriesId: Uuid,
        newTemplate: EventInput,
        durationMinutes: Int,
        createdBy: Uuid,
        now: LocalDateTime,
        rows: List<ResultRow>? = null,
        clickedCoverImageId: Uuid? = null,
        // V1.9.113 / V1.9.356 -- the encounter space per occurrence (an unchanged space is not re-checked).
        resolveSpace: (ResultRow) -> Uuid? = { newTemplate.encounterSpaceId?.let { space -> Uuid.parse(space) } },
        actor: CurrentMember? = null,
        wallNow: LocalDateTime = now,
    ): EditApplyResult {
        val inScope =
            rows ?: EventStore.findSeriesEventsByOriginalStarts(seriesId = seriesId, originalStarts = scopePlan.affectedOriginalStarts)
        val classified = EventSeriesScopeClassifier.classify(rows = inScope, scope = scope, wallNow = wallNow, skipPast = false)
        val skipped = classified.skipped.toMutableList()
        val writeRows = classified.write.sortedBy { it[EventTable.id].toString() }
        val roomId = newTemplate.roomId?.let { Uuid.parse(it) }
        val offset = registrationOffset(registrationClosesAt = newTemplate.registrationClosesAt, startsAt = newTemplate.startsAt)
        val newAlt = EventPolicy.normalizedCoverImageAlt(newTemplate.coverImageAlt)
        writeRows.forEach { EventStore.lockEventForUpdate(it[EventTable.id]) }

        val affectedIds = mutableListOf<Uuid>()
        val consentChanges = mutableListOf<Pair<Uuid, Boolean>>()
        val captureWithdrawn = mutableListOf<Uuid>()
        for (row in writeRows) {
            val eventId = row[EventTable.id]
            val startsAt = row[EventTable.startsAt]
            val endsAt = startsAt.plusMinutesKt(durationMinutes)
            if (roomId != null) {
                if (scope == EventSeriesEditScope.THIS) {
                    EventRoomCollisionGuard.assertNoOverlap(
                        roomId = roomId,
                        startsAt = startsAt,
                        endsAt = endsAt,
                        excludingEventId = eventId,
                    )
                } else if (EventRoomCollisionGuard.overlaps(
                        roomId = roomId,
                        startsAt = startsAt,
                        endsAt = endsAt,
                        excludingEventId = eventId,
                    )
                ) {
                    skipped += EventSeriesScopeClassifier.skippedDto(row = row, reason = SeriesSkipReason.ROOM_CONFLICT)
                    continue
                }
            }
            val feeChanged =
                newTemplate.feeAmount.compareTo(row[EventTable.feeAmount]) != 0 || newTemplate.feeCurrency != row[EventTable.feeCurrency]
            val feeLocked = feeChanged && EventStore.hasNonInactiveRegistration(eventId)
            if (feeLocked) skipped += EventSeriesScopeClassifier.skippedDto(row = row, reason = SeriesSkipReason.FEE_LOCKED)
            val rowCover = row[EventTable.coverImageId]
            // Same rule as EventSeriesCoverPropagation: a date without a picture of its own follows the clicked date.
            val sameCover = scope == EventSeriesEditScope.THIS || rowCover == null || rowCover == clickedCoverImageId
            val alt = if (sameCover) newAlt else row[EventTable.coverImageAlt]
            if (!sameCover &&
                alt != newAlt
            ) {
                skipped += EventSeriesScopeClassifier.skippedDto(row = row, reason = SeriesSkipReason.OWN_COVER_IMAGE)
            }
            val registrationClosesAt = offset?.let { startsAt.plusMinutesKt(it.toInt()) }
            EventStore.updateEvent(
                id = eventId,
                title = newTemplate.title.trim(),
                description = newTemplate.description.trim(),
                locationText = newTemplate.locationText?.trim()?.takeIf { it.isNotBlank() },
                onlineUrl = newTemplate.onlineUrl?.trim()?.takeIf { it.isNotBlank() },
                startsAt = startsAt,
                endsAt = endsAt,
                capacity = newTemplate.capacity,
                feeAmount = if (feeLocked) null else newTemplate.feeAmount,
                feeCurrency = if (feeLocked) null else newTemplate.feeCurrency,
                visibility = newTemplate.visibility,
                registrationClosesAt = registrationClosesAt,
                roomId = roomId,
                summary = EventPolicy.normalizedSummary(newTemplate.summary),
                coverImageAlt = alt,
                onlineUrlPublic = newTemplate.onlineUrlPublic,
                onlineKind = newTemplate.onlineKind,
                encounterSpaceId = resolveSpace(row),
            )
            // V1.9.113: the occurrence's conference follows the edit (veto while it runs, window follows the kind).
            EventOnlineLifecycle.onEventSaved(
                eventId = eventId,
                kind = newTemplate.onlineKind,
                startsAt = startsAt,
                endsAt = endsAt,
                previousVisibility = row[EventTable.visibility],
                newVisibility = newTemplate.visibility,
                previousRegistrationClosesAt = row[EventTable.registrationClosesAt],
                newRegistrationClosesAt = registrationClosesAt,
            )
            val wanted = newTemplate.translationConsent
            if (actor != null && wanted != null && wanted != row[EventTable.translationConsent]) {
                if (EventTranslationConsent.set(eventId = eventId, consent = wanted, actorId = actor.memberId, now = now)) {
                    consentChanges += eventId to wanted
                }
            }
            // Switching away from a Lapis conference withdraws the release (EventOnlineLifecycle); the audit trail must show it.
            if (actor != null && releasedOf(row) && !releasedOf(EventStore.getEventOrThrow(eventId))) {
                captureWithdrawn += eventId
            }
            affectedIds += eventId
        }

        if (scope == EventSeriesEditScope.THIS) {
            EventStore.markSeriesEventsDetached(affectedIds)
        }

        val split = scopePlan.split
        val touchedSegments = writeRows.filter { it[EventTable.id] in affectedIds }.mapNotNull { it[EventTable.seriesId] }.toMutableSet()
        if (split != null) {
            val newSeriesId = Uuid.random()
            val originalSeries = EventStore.getSeriesOrThrow(seriesId)
            EventStore.insertSeries(
                id = newSeriesId,
                rrule = split.newSeriesRrule,
                dtstart = split.newSeriesDtstart,
                timezone = originalSeries[EventSeriesTable.timezone],
                durationMinutes = durationMinutes,
                splitFromSeriesId = seriesId,
                createdBy = createdBy,
                createdAt = now,
            )
            EventStore.updateSeriesRrule(id = seriesId, rrule = split.originalSeriesRrule)
            // The MEMBERSHIP set: every row of the later part, detached and cancelled ones too.
            val members =
                EventStore
                    .findSeriesEventsByOriginalStarts(seriesId = seriesId, originalStarts = scopePlan.membershipOriginalStarts)
                    .map { it[EventTable.id] }
            EventStore.repointSeriesId(eventIds = members, newSeriesId = newSeriesId)
            EventStore.moveExtraDates(from = seriesId, to = newSeriesId, fromInclusive = split.newSeriesDtstart)
            // The truncated original keeps its old duration.
            touchedSegments -= seriesId
        } else if (scope == EventSeriesEditScope.THIS) {
            touchedSegments.clear()
        }
        // The ICS master's DTEND follows the duration of the segments that were edited.
        touchedSegments.forEach { EventStore.updateSeriesDuration(id = it, durationMinutes = durationMinutes) }

        if (actor != null) {
            consentChanges.forEach { (id, value) -> auditTranslationConsent(actor = actor, eventId = id, before = !value, after = value) }
            captureWithdrawn.forEach { auditCaptureWithdrawn(actor = actor, eventId = it) }
        }
        return EditApplyResult(affectedEventIds = affectedIds, skipped = skipped)
    }

    /**
     * Deletes or cancels [scopePlan]'s affected occurrences of [seriesId]: hard-deletes an
     * instance with ZERO `event_registration` rows of any status ([EventStore.deleteEventHard]);
     * cancels (status -> CANCELLED, active registrations -> CANCELLED, same effect as
     * `EventService.cancelEvent`'s single-event path) every instance that has at least one. Locks
     * every affected row first, ascending UUID order, same discipline as [applyEdit]. Returns the
     * resolved mail notices (to/name) for the caller to send AFTER the transaction commits.
     */
    fun deleteOrCancel(
        scope: EventSeriesEditScope,
        scopePlan: EventSeriesScopeEngine.ScopePlan,
        seriesId: Uuid,
        now: LocalDateTime,
        // V1.9.356 -- the rows of the whole line in scope (default: this segment).
        rows: List<ResultRow>? = null,
    ): EditApplyResult {
        val affectedRows =
            (rows ?: EventStore.findSeriesEventsByOriginalStarts(seriesId = seriesId, originalStarts = scopePlan.affectedOriginalStarts))
                .sortedBy { it[EventTable.id].toString() }
        val deletedCovers = mutableSetOf<Uuid>()

        val affectedIds = mutableListOf<Uuid>()
        val notices = mutableListOf<SeriesCancellationNotice>()
        for (row in affectedRows) {
            val eventId = row[EventTable.id]
            EventStore.lockEventForUpdate(eventId)
            val registrationCount = EventStore.countAllRegistrationsForEvents(listOf(eventId))
            if (registrationCount == 0) {
                row[EventTable.coverImageId]?.let { deletedCovers += it }
                EventStore.deleteEventHard(eventId)
            } else {
                if (row[EventTable.status] != EventStatus.CANCELLED) {
                    EventStore.setStatus(id = eventId, status = EventStatus.CANCELLED, cancelledAt = now)
                }
                val activeRegistrations =
                    EventStore.listByEvent(eventId = eventId).filter { r ->
                        r[EventRegistrationTable.status] !in network.lapis.cloud.shared.domain.EventRegistrationStatusSets.INACTIVE
                    }
                activeRegistrations.forEach { r -> EventStore.cancelRegistration(id = r[EventRegistrationTable.id], now = now) }
                notices +=
                    activeRegistrations.mapNotNull { r ->
                        val memberId = r[EventRegistrationTable.memberId]
                        val to = if (memberId != null) EventStore.memberEmailOrNull(memberId) else r[EventRegistrationTable.guestEmail]
                        val name =
                            if (memberId != null) {
                                EventStore.memberDisplayNameOrNull(memberId) ?: ""
                            } else {
                                r[EventRegistrationTable.guestName] ?: ""
                            }
                        to?.let { SeriesCancellationNotice(to = it, recipientName = name) }
                    }
            }
            affectedIds += eventId
        }
        if (scope == EventSeriesEditScope.THIS) {
            EventStore.markSeriesEventsDetached(affectedIds)
        }
        // The caller holds the line lock: counting references now is safe; the files go after the commit.
        return EditApplyResult(
            affectedEventIds = affectedIds,
            notices = notices,
            freedCoverIds = EventCoverReferences.unreferenced(deletedCovers),
        )
    }
}

/** `LocalDateTime + N minutes`, without pulling in a `DateTimeUnit`/`TimeZone` conversion -- the series' own [ZoneId] wall-clock arithmetic already happened in [RecurrenceExpander.expand]; this only adds a fixed duration to an already-resolved wall-clock occurrence start. */
private fun LocalDateTime.plusMinutesKt(minutes: Int): LocalDateTime =
    this.toJavaLocalDateTime().plusMinutes(minutes.toLong()).toKotlinLocalDateTime()
