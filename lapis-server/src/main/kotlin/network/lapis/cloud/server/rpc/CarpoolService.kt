package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.plus
import kotlinx.datetime.toJavaLocalTime
import kotlinx.datetime.toKotlinLocalTime
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.carpool.CarpoolAction
import network.lapis.cloud.server.carpool.CarpoolDeps
import network.lapis.cloud.server.carpool.CarpoolFederationStore
import network.lapis.cloud.server.carpool.CarpoolInviteeSearch
import network.lapis.cloud.server.carpool.CarpoolMessages
import network.lapis.cloud.server.carpool.CarpoolNotice
import network.lapis.cloud.server.carpool.CarpoolNoticeKind
import network.lapis.cloud.server.carpool.CarpoolParticipations
import network.lapis.cloud.server.carpool.CarpoolReceivedStore
import network.lapis.cloud.server.carpool.CarpoolWithdrawalKey
import network.lapis.cloud.server.carpool.CarpoolWithdrawalTarget
import network.lapis.cloud.server.carpool.mayPullCarpoolFeed
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.CarpoolParticipationTable
import network.lapis.cloud.server.db.generated.CarpoolPostingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.partner.ForeignText
import network.lapis.cloud.server.partner.PartnerOriginDirectory
import network.lapis.cloud.server.partner.PartnerServerStore
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.server.translation.CarpoolTranslationCleanup
import network.lapis.cloud.server.translation.CarpoolTranslationConsent
import network.lapis.cloud.server.translation.OrganizationTranslationSwitch
import network.lapis.cloud.server.translation.TranslatableContentType
import network.lapis.cloud.server.translation.TranslatableField
import network.lapis.cloud.server.translation.TranslationLanguages
import network.lapis.cloud.server.translation.TranslationState
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CarpoolFederationAvailabilityDto
import network.lapis.cloud.shared.domain.CarpoolFederationLimits
import network.lapis.cloud.shared.domain.CarpoolFederationOptInAuditSnapshot
import network.lapis.cloud.shared.domain.CarpoolFederationReachDto
import network.lapis.cloud.shared.domain.CarpoolInviteeCandidateDto
import network.lapis.cloud.shared.domain.CarpoolMessagePageDto
import network.lapis.cloud.shared.domain.CarpoolMyParticipationDto
import network.lapis.cloud.shared.domain.CarpoolMyParticipationRef
import network.lapis.cloud.shared.domain.CarpoolParticipantDto
import network.lapis.cloud.shared.domain.CarpoolParticipationStatus
import network.lapis.cloud.shared.domain.CarpoolPassengerHintDto
import network.lapis.cloud.shared.domain.CarpoolPostingDto
import network.lapis.cloud.shared.domain.CarpoolPostingInput
import network.lapis.cloud.shared.domain.CarpoolPostingType
import network.lapis.cloud.shared.domain.CarpoolPrivacy
import network.lapis.cloud.shared.domain.CarpoolTeaser
import network.lapis.cloud.shared.domain.CarpoolTranslationConsentAuditSnapshot
import network.lapis.cloud.shared.domain.DirectMessageDto
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.PartnerCarpoolHintDto
import network.lapis.cloud.shared.domain.PartnerCarpoolHintLimits
import network.lapis.cloud.shared.domain.PartnerCarpoolHintPageDto
import network.lapis.cloud.shared.domain.projectCarpoolTeaser
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.ICarpoolService
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private const val MAX_FEED_SIZE = 200
private const val MAX_MEETING_NOTE_LENGTH = 200

/** V1.9.347: the list waits at most this long for the translation jobs of ONE request (further capped by the service's own budget). */
private const val TRANSLATION_WAIT_MS = 1500L

/**
 * Welle V1.9.12 "Mitfahrzentrale" -- Fahrten anbieten/suchen, bearbeiten, löschen und die Kontaktaufnahme sind ORGANIZATION_MEMBER-
 * exklusiv ([requireActiveMembership]). Kein eigenes `NavVisibility`-Prädikat für ACTIVE (Repo-Konvention): innerhalb der Sidebar-Gruppe
 * `MEMBERSHIP` fällt die Mitfahrzentrale unter das gruppenweite `showsMembershipSection`.
 *
 * **V1.9.125 "Mitfahrten" -- ÄNDERUNG DER ZUGRIFFSREGEL.** Eine namentliche Allowlist von sechs Methoden steht zusätzlich ACTIVE, GUEST und
 * FRIEND offen ([requireCarpoolPassengerMembership], [MemberStatusSets.CARPOOL_PASSENGER]): [listPostings] (für Nicht-Mitglieder nur
 * zukünftige Angebote, ohne Freitext), [requestParticipation], [confirmParticipation], [declineParticipation], [withdrawParticipation],
 * [listMyParticipations]. Alles andere bleibt [requireActiveMembership]. `CarpoolAccessTripwireTest` pinnt die Methodenliste und verbietet jede
 * weitere Verwendung des Passagier-Guards.
 *
 * **V1.9.317 (Welle 5):** `listPartnerCarpoolHints` und `getCarpoolFederationReach` sind ACTIVE-only ([requireActiveMembership], nicht auf der Passagier-Allowlist);
 * die Seite wird erst NACH dem Gate geprüft, ein Nicht-Mitglied erfährt also nichts.
 *
 * **Feed-Sichtbarkeit vs. endgültige Löschung**: [listPostings] zeigt nur `departure_date >= heute` -- ein Eintrag verschwindet aus dem Feed
 * am Tag NACH der Abfahrt, wird aber erst [network.lapis.cloud.server.carpool.CarpoolRetention.RETENTION_DAYS_AFTER_DEPARTURE] Tage später
 * endgültig gelöscht (samt Mitfahrten), damit ein Mitglied eine knapp abgelaufene eigene Fahrt noch kurz duplizieren kann
 * ([listMyPostings] zeigt eigene abgelaufene Einträge weiterhin, markiert als `isPast`).
 *
 * **Kontaktaufnahme** läuft über eine ganz normale Direktnachricht ([contactAuthor] ruft [insertDirectMessage]) -- kein eigenes
 * Carpool-Nachrichtensystem, kein `authorMemberId`-Feld im DTO (Larry Teslers Auflage). Gäste und Freunde können keine Direktnachricht
 * senden oder lesen; für sie gibt es das Treffpunkt-Feld ([setMeetingNote]), sichtbar nur für den Fahrer und bestätigte Mitfahrer.
 *
 * **V1.9.139 -- ÄNDERUNG DER ZUGRIFFSREGEL (eng).** Drei weitere Methoden ([sendCarpoolMessage], [carpoolMessages], [endCarpoolThread]) stehen der
 * Passagier-Allowlist offen, aber nur für den Fahrer und die bestätigte Person der jeweiligen Mitfahrt ([CarpoolMessages.requireAccess]); jeder
 * andere Zugriff ist die konstante Nicht-gefunden-Antwort. Die Direktnachrichten bleiben unverändert Mitgliedern vorbehalten.
 *
 * Die Zustandslogik der Mitfahrten liegt in [CarpoolParticipations] (Sperrreihenfolge: erst die Fahrt, dann die Mitfahrt). Hier wird sie nur
 * mit Zugriffsprüfung, Ratenbegrenzung (VOR der Transaktion) und dem Versand der Benachrichtigungen NACH dem Commit verdrahtet.
 */
class CarpoolService internal constructor(
    private val call: ApplicationCall,
    private val deps: CarpoolDeps,
) : ICarpoolService {
    constructor(call: ApplicationCall) : this(call = call, deps = CarpoolDeps())

    override suspend fun listPostings(type: CarpoolPostingType?): List<CarpoolPostingDto> {
        val current = resolveCurrentMember(call)
        return transaction {
            val status = requireCarpoolPassengerMembership(memberId = current.memberId)
            loadFeed(memberId = current.memberId, type = type, isMember = status in MemberStatusSets.CARPOOL_DRIVER)
        }
    }

    /** The feed of [listPostings] and [listPostingsInLanguage] (one query shape, one place). Must run inside a `transaction {}`. */
    private fun loadFeed(
        memberId: Uuid,
        type: CarpoolPostingType?,
        isMember: Boolean,
    ): List<CarpoolPostingDto> {
        val today = OrganizationTimeZone.today()
        // A guest or friend only ever sees offers (a request is a member's own search) -- the type filter is ignored for them.
        val effectiveType = if (isMember) type else CarpoolPostingType.OFFER
        val rows =
            baseQuery()
                .where {
                    (CarpoolPostingTable.departureDate greaterEq today) and
                        (effectiveType?.let { CarpoolPostingTable.type eq it } ?: Op.TRUE)
                }.orderBy(
                    CarpoolPostingTable.departureDate to SortOrder.ASC,
                    CarpoolPostingTable.departureTime to SortOrder.ASC_NULLS_LAST,
                    CarpoolPostingTable.createdAt to SortOrder.ASC,
                ).limit(MAX_FEED_SIZE)
                .toList()
        return toDtos(rows = rows, currentMemberId = memberId, today = today, isMember = isMember)
    }

    override suspend fun listMyPostings(): List<CarpoolPostingDto> {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            val today = OrganizationTimeZone.today()
            val rows =
                baseQuery()
                    .where { CarpoolPostingTable.authorMemberId eq current.memberId }
                    .orderBy(
                        CarpoolPostingTable.departureDate to SortOrder.DESC,
                        CarpoolPostingTable.departureTime to SortOrder.DESC_NULLS_LAST,
                    ).toList()
            toDtos(rows = rows, currentMemberId = current.memberId, today = today, isMember = true)
        }
    }

    override suspend fun createPosting(input: CarpoolPostingInput): CarpoolPostingDto {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            val today = OrganizationTimeZone.today()
            val validated = CarpoolValidation.validate(input = input, today = today)
            CarpoolValidation.requireUnderQuota(authorMemberId = current.memberId, today = today)
            val now = DbClock.nowLocalDateTime()
            val id = Uuid.random()
            CarpoolPostingTable.insert {
                it[CarpoolPostingTable.id] = id
                it[authorMemberId] = current.memberId
                it[type] = validated.type
                it[fromPlace] = validated.fromPlace
                it[toPlace] = validated.toPlace
                it[departureDate] = validated.departureDate
                it[departureTime] = validated.departureTime?.toJavaLocalTime()
                it[seatsOffered] = validated.seatsOffered
                it[notes] = validated.notes
                it[createdAt] = now
                it[updatedAt] = now
            }
            singleDto(id = id, currentMemberId = current.memberId, today = today)
        }
    }

    override suspend fun updatePosting(
        id: String,
        input: CarpoolPostingInput,
    ): CarpoolPostingDto {
        val current = resolveCurrentMember(call)
        val (dto, notices) =
            transaction {
                requireActiveMembership(memberId = current.memberId)
                val postingId = CarpoolParticipations.parseId(id)
                val today = OrganizationTimeZone.today()
                // The posting lock comes first, before anything else touches this trip's participations.
                val existing = CarpoolParticipations.lockPosting(postingId) ?: CarpoolParticipations.notFound()
                if (existing[CarpoolPostingTable.authorMemberId] != current.memberId) {
                    throw ForbiddenException("Only the author may edit this posting")
                }
                val validated = CarpoolValidation.validate(input = input, today = today)
                CarpoolValidation.requireUnderQuota(authorMemberId = current.memberId, today = today, excludingPostingId = postingId)
                val active = CarpoolParticipations.activeParticipants(postingId)
                val confirmed = CarpoolParticipations.confirmedCount(postingId)
                if (validated.type == CarpoolPostingType.REQUEST && active.isNotEmpty()) {
                    throw ConflictException("Diese Fahrt hat offene oder bestätigte Mitfahrten und kann kein Gesuch werden.")
                }
                if (validated.type == CarpoolPostingType.OFFER && (validated.seatsOffered ?: 0) < confirmed) {
                    throw ConflictException("Es sind bereits $confirmed Mitfahrten bestätigt.")
                }
                val changedForPassengers =
                    existing[CarpoolPostingTable.fromPlace] != validated.fromPlace ||
                        existing[CarpoolPostingTable.toPlace] != validated.toPlace ||
                        existing[CarpoolPostingTable.departureDate] != validated.departureDate ||
                        existing[CarpoolPostingTable.departureTime]?.toKotlinLocalTime() != validated.departureTime
                CarpoolPostingTable.update({ CarpoolPostingTable.id eq postingId }) {
                    // Stolperfalle 7 (Plan V1.9.12): seatsOffered aktiv auf NULL setzen bei Typwechsel OFFER -> REQUEST, sonst verletzt ein
                    // reines Feld-Update den DB-CHECK (chk_carpool_posting_seats) -- CarpoolValidation.validate hat bereits sichergestellt,
                    // dass validated.seatsOffered zu validated.type passt.
                    it[type] = validated.type
                    it[fromPlace] = validated.fromPlace
                    it[toPlace] = validated.toPlace
                    it[departureDate] = validated.departureDate
                    it[departureTime] = validated.departureTime?.toJavaLocalTime()
                    it[seatsOffered] = validated.seatsOffered
                    it[notes] = validated.notes
                    if (validated.type == CarpoolPostingType.REQUEST) it[meetingNote] = null
                    it[updatedAt] = DbClock.nowLocalDateTime()
                }
                // V1.9.347: a changed note has a new hash -- the translations of the old text go (the consent stays, like for an event).
                CarpoolTranslationCleanup.onNotesChanged(postingId = postingId, newNotes = validated.notes)
                // V1.9.311: a REQUEST can never be shared -- the consent ends with the type change (the store keeps the monopoly on the column).
                // V1.9.313: a trip that is no longer shareable (a request, or without a postal code) is reported as withdrawn, with the OLD date (what a
                // partner may have cached). A trip that stays shareable gets no tombstone: the same hint id carries the new content in the next snapshot.
                if (existing[CarpoolPostingTable.federationOptIn]) {
                    val stillShareable =
                        validated.type == CarpoolPostingType.OFFER &&
                            projectCarpoolTeaser(
                                fromPlace = validated.fromPlace,
                                toPlace = validated.toPlace,
                                departureDate = validated.departureDate,
                                teaserId = CarpoolTeaser.PREVIEW_ID,
                            ) != null
                    val oldDate = existing[CarpoolPostingTable.departureDate]
                    val movedOutOfWindow =
                        stillShareable &&
                            validated.departureDate > today.plus(CarpoolFederationLimits.MAX_DAYS_AHEAD, DateTimeUnit.DAY) &&
                            oldDate <= today.plus(CarpoolFederationLimits.MAX_DAYS_AHEAD, DateTimeUnit.DAY)
                    if (!stillShareable || movedOutOfWindow) {
                        CarpoolFederationStore.withdraw(
                            targets = listOf(CarpoolWithdrawalTarget(postingId = postingId, departureDate = oldDate)),
                            partnerId = null,
                            ids = CarpoolWithdrawalKey.current(),
                            now = DbClock.nowLocalDateTime(),
                            clearOptIn = !stillShareable,
                            requireServed = true,
                        )
                    }
                }
                val notices =
                    if (changedForPassengers) {
                        active.map {
                            CarpoolNotice(
                                recipientId = it,
                                kind = CarpoolNoticeKind.POSTING_CHANGED,
                                date = validated.departureDate,
                                fromPlace = validated.fromPlace,
                                toPlace = validated.toPlace,
                            )
                        }
                    } else {
                        emptyList()
                    }
                singleDto(id = postingId, currentMemberId = current.memberId, today = today) to notices
            }
        deps.notifier.dispatch(notices)
        return dto
    }

    override suspend fun deletePosting(id: String) {
        val current = resolveCurrentMember(call)
        val notices =
            transaction {
                requireActiveMembership(memberId = current.memberId)
                val postingId = CarpoolParticipations.parseId(id)
                val existing = CarpoolParticipations.lockPosting(postingId) ?: CarpoolParticipations.notFound()
                if (existing[CarpoolPostingTable.authorMemberId] != current.memberId) {
                    throw ForbiddenException("Only the author may delete this posting")
                }
                val affected = CarpoolParticipations.activeParticipants(postingId)
                // V1.9.313: a trip that was shared is reported as withdrawn BEFORE the row disappears (the trip lock is held).
                if (existing[CarpoolPostingTable.federationOptIn]) {
                    CarpoolFederationStore.withdraw(
                        targets =
                            listOf(
                                CarpoolWithdrawalTarget(postingId = postingId, departureDate = existing[CarpoolPostingTable.departureDate]),
                            ),
                        partnerId = null,
                        ids = CarpoolWithdrawalKey.current(),
                        now = DbClock.nowLocalDateTime(),
                        clearOptIn = false,
                        requireServed = true,
                    )
                }
                // Explicit delete first: correct whatever the foreign key's ON DELETE rule is.
                CarpoolParticipations.deleteAllOf(postingId)
                // V1.9.347: the stored translations of the note go with the trip (content_translation LAST in the lock order).
                CarpoolTranslationCleanup.onDeleted(listOf(postingId))
                CarpoolPostingTable.deleteWhere { CarpoolPostingTable.id eq postingId }
                affected.map {
                    CarpoolNotice(
                        recipientId = it,
                        kind = CarpoolNoticeKind.POSTING_DELETED,
                        date = existing[CarpoolPostingTable.departureDate],
                        fromPlace = existing[CarpoolPostingTable.fromPlace],
                        toPlace = existing[CarpoolPostingTable.toPlace],
                    )
                }
            }
        deps.notifier.dispatch(notices)
    }

    override suspend fun contactAuthor(
        postingId: String,
        message: String,
    ): DirectMessageDto {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            val id = CarpoolParticipations.parseId(postingId)
            val validatedMessage = CarpoolValidation.validateContactMessage(message)
            val today = OrganizationTimeZone.today()
            // Eigener Blick auf "abgelaufen": der Feed-Filter in listPostings greift zwar schon vorher, aber ein Client könnte theoretisch
            // eine gecachte Posting-ID senden.
            val row =
                CarpoolPostingTable
                    .selectAll()
                    .where { (CarpoolPostingTable.id eq id) and (CarpoolPostingTable.departureDate greaterEq today) }
                    .singleOrNull() ?: throw NotFoundException("Carpool posting not found or expired")
            val authorId = row[CarpoolPostingTable.authorMemberId]
            if (authorId == current.memberId) throw ConflictException("Cannot contact yourself")
            insertDirectMessage(senderId = current.memberId, recipientId = authorId, body = validatedMessage)
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // V1.9.125 "Mitfahrten"
    // ---------------------------------------------------------------------------------------------------------------------------------

    override suspend fun requestParticipation(postingId: String): CarpoolMyParticipationDto {
        val current = resolveCurrentMember(call)
        deps.rateLimiter.checkAndRecord(memberId = current.memberId, action = CarpoolAction.REQUEST)
        val (dto, notices) =
            transaction {
                requireCarpoolPassengerMembership(memberId = current.memberId)
                val id = CarpoolParticipations.parseId(postingId)
                val today = OrganizationTimeZone.today()
                val result = CarpoolParticipations.request(actor = current, postingId = id, today = today, now = DbClock.nowLocalDateTime())
                CarpoolParticipations.myParticipation(participationId = result.participationId, today = today) to result.notices
            }
        deps.notifier.dispatch(notices)
        return dto
    }

    override suspend fun findInvitee(
        firstName: String,
        lastName: String,
    ): List<CarpoolInviteeCandidateDto> {
        val current = resolveCurrentMember(call)
        // Over the limit the answer has the SAME shape as "nobody found" -- the limit itself must not become a signal.
        if (!deps.rateLimiter.tryAcquire(memberId = current.memberId, action = CarpoolAction.FIND)) return emptyList()
        val hits =
            transaction {
                requireActiveMembership(memberId = current.memberId)
                CarpoolInviteeSearch.find(driverId = current.memberId, firstName = firstName, lastName = lastName)
            }
        return hits.map { hit ->
            CarpoolInviteeCandidateDto(
                personRef = deps.refStore.issue(driverId = current.memberId, personId = hit.memberId),
                displayName = hit.displayName,
                memberStatus = hit.status,
            )
        }
    }

    override suspend fun inviteParticipant(
        postingId: String,
        personRef: String,
    ): CarpoolParticipantDto {
        val current = resolveCurrentMember(call)
        deps.rateLimiter.checkAndRecord(memberId = current.memberId, action = CarpoolAction.INVITE)
        val (dto, notices) =
            transaction {
                requireActiveMembership(memberId = current.memberId)
                val id = CarpoolParticipations.parseId(postingId)
                val personId = deps.refStore.resolve(driverId = current.memberId, token = personRef) ?: CarpoolParticipations.notFound()
                val now = DbClock.nowLocalDateTime()
                val result =
                    CarpoolParticipations.invite(
                        actor = current,
                        postingId = id,
                        personId = personId,
                        today = OrganizationTimeZone.today(),
                        now = now,
                    )
                val participant =
                    CarpoolParticipations
                        .listParticipants(driverId = current.memberId, postingId = id, now = now)
                        .first { it.id == result.participationId.toString() }
                participant to result.notices
            }
        deps.notifier.dispatch(notices)
        return dto
    }

    override suspend fun confirmParticipation(participationId: String): CarpoolParticipationStatus =
        decide(
            participationId = participationId,
        ) { actor, id, today, now -> CarpoolParticipations.confirm(actor = actor, participationId = id, today = today, now = now) }

    override suspend fun declineParticipation(participationId: String): CarpoolParticipationStatus =
        decide(
            participationId = participationId,
        ) { actor, id, today, now -> CarpoolParticipations.decline(actor = actor, participationId = id, today = today, now = now) }

    override suspend fun withdrawParticipation(participationId: String): CarpoolParticipationStatus =
        decide(
            participationId = participationId,
        ) { actor, id, today, now -> CarpoolParticipations.withdraw(actor = actor, participationId = id, today = today, now = now) }

    private fun decide(
        participationId: String,
        action: (CurrentMember, Uuid, LocalDate, LocalDateTime) -> CarpoolParticipations.Result,
    ): CarpoolParticipationStatus {
        val current = resolveCurrentMember(call)
        deps.rateLimiter.checkAndRecord(memberId = current.memberId, action = CarpoolAction.DECIDE)
        val result =
            transaction {
                requireCarpoolPassengerMembership(memberId = current.memberId)
                val id = CarpoolParticipations.parseId(participationId)
                action(current, id, OrganizationTimeZone.today(), DbClock.nowLocalDateTime())
            }
        deps.notifier.dispatch(result.notices)
        return result.status
    }

    override suspend fun listMyParticipations(): List<CarpoolMyParticipationDto> {
        val current = resolveCurrentMember(call)
        return transaction {
            requireCarpoolPassengerMembership(memberId = current.memberId)
            CarpoolParticipations.listMine(
                personId = current.memberId,
                today = OrganizationTimeZone.today(),
                now = DbClock.nowLocalDateTime(),
            )
        }
    }

    override suspend fun listParticipants(postingId: String): List<CarpoolParticipantDto> {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            val id = CarpoolParticipations.parseId(postingId)
            CarpoolParticipations.listParticipants(driverId = current.memberId, postingId = id, now = DbClock.nowLocalDateTime())
        }
    }

    override suspend fun setMeetingNote(
        postingId: String,
        note: String?,
    ): CarpoolPostingDto {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            val id = CarpoolParticipations.parseId(postingId)
            val trimmed = note?.trim()?.takeIf { it.isNotEmpty() }
            if (trimmed != null && trimmed.length > MAX_MEETING_NOTE_LENGTH) {
                throw ConflictException("Der Treffpunkt darf höchstens $MAX_MEETING_NOTE_LENGTH Zeichen lang sein.")
            }
            val posting = CarpoolParticipations.lockPosting(id) ?: CarpoolParticipations.notFound()
            if (posting[CarpoolPostingTable.authorMemberId] != current.memberId ||
                posting[CarpoolPostingTable.type] != CarpoolPostingType.OFFER
            ) {
                CarpoolParticipations.notFound()
            }
            CarpoolPostingTable.update({ CarpoolPostingTable.id eq id }) {
                it[meetingNote] = trimmed
                it[updatedAt] = DbClock.nowLocalDateTime()
            }
            singleDto(id = id, currentMemberId = current.memberId, today = OrganizationTimeZone.today())
        }
    }

    override suspend fun getPassengerHint(
        from: LocalDate,
        to: LocalDate,
    ): CarpoolPassengerHintDto {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            CarpoolParticipations.passengerHint(driverId = current.memberId, from = from, to = to)
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // V1.9.311 "Mitfahrzentrale-Foederation" W1: switches only -- nothing is transferred.
    // ---------------------------------------------------------------------------------------------------------------------------------

    override suspend fun getCarpoolFederationAvailability(): CarpoolFederationAvailabilityDto {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            CarpoolFederationAvailabilityDto(enabled = CarpoolFederationStore.settings().enabled)
        }
    }

    override suspend fun listPartnerCarpoolHints(page: Int): PartnerCarpoolHintPageDto {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            // The page is checked AFTER the gate: a non-member always gets the refusal and learns nothing else.
            if (page !in 0..PartnerCarpoolHintLimits.MAX_PAGE) throw BadRequestException("Ungültige Seite.")
            if (!CarpoolFederationStore.settings().enabled) {
                return@transaction PartnerCarpoolHintPageDto(
                    items = emptyList(),
                    hasMore = false,
                )
            }
            val now = DbClock.nowLocalDateTime()
            val result = CarpoolReceivedStore.listForMembers(today = OrganizationTimeZone.today(), now = now, page = page)
            PartnerCarpoolHintPageDto(
                items =
                    result.items.map {
                        PartnerCarpoolHintDto(
                            departureDate = it.departureDate,
                            fromPostcodeArea = it.fromPostcodeArea,
                            toPostcodeArea = it.toPostcodeArea,
                            originHost = it.originHost,
                        )
                    },
                hasMore = result.hasMore,
                origins = PartnerOriginDirectory.infosFor(result.items.map { it.originHost }),
            )
        }
    }

    override suspend fun getCarpoolFederationReach(): CarpoolFederationReachDto {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            val settings = CarpoolFederationStore.settings()
            if (!settings.enabled) return@transaction CarpoolFederationReachDto(enabled = false, partners = emptyList(), maxHops = 0)
            val patterns = PartnerServerStore.blockPatterns()
            // The label is deliberately NOT the one of the public partner feed: only the administrator's display name (cleaned) or the host, never
            // the name the partner announced itself.
            val labels =
                PartnerServerStore
                    .listPartners()
                    .filter { it.mayPullCarpoolFeed(patterns) }
                    .map { ForeignText.clean(raw = it.displayName, maxChars = 100) ?: it.host }
                    .distinct()
                    .sortedWith(compareBy({ it.lowercase() }, { it }))
            CarpoolFederationReachDto(
                enabled = true,
                partners = labels.take(PartnerCarpoolHintLimits.MAX_REACH_PARTNERS),
                maxHops = minOf(settings.hopLimit, CarpoolFederationLimits.MAX_HOPS),
                partnersTruncated = labels.size > PartnerCarpoolHintLimits.MAX_REACH_PARTNERS,
            )
        }
    }

    override suspend fun setCarpoolPostingFederationOptIn(
        postingId: String,
        optIn: Boolean,
    ): CarpoolPostingDto {
        val current = resolveCurrentMember(call)
        deps.rateLimiter.checkAndRecord(memberId = current.memberId, action = CarpoolAction.DECIDE)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            val id = CarpoolParticipations.parseId(postingId)
            val today = OrganizationTimeZone.today()
            val posting = CarpoolParticipations.lockPosting(id) ?: CarpoolParticipations.notFound()
            // A foreign trip (also for an admin) gets the constant not-found answer: nothing can be enumerated.
            if (posting[CarpoolPostingTable.authorMemberId] != current.memberId) CarpoolParticipations.notFound()
            if (optIn) {
                if (posting[CarpoolPostingTable.type] != CarpoolPostingType.OFFER) {
                    throw ConflictException("Nur ein Fahrtangebot kann an Partnerorganisationen weitergegeben werden.")
                }
                if (!CarpoolFederationStore.settings().enabled) {
                    throw ConflictException("Der Austausch mit Partnerorganisationen ist nicht eingeschaltet.")
                }
                val teaser =
                    projectCarpoolTeaser(
                        fromPlace = posting[CarpoolPostingTable.fromPlace],
                        toPlace = posting[CarpoolPostingTable.toPlace],
                        departureDate = posting[CarpoolPostingTable.departureDate],
                        teaserId = CarpoolTeaser.PREVIEW_ID,
                    )
                if (teaser == null) {
                    throw ConflictException("Start oder Ziel hat keine Postleitzahl, diese Fahrt kann nicht geteilt werden.")
                }
            }
            // Withdrawal is always allowed. Unchanged = no write and no audit.
            if (CarpoolFederationStore.optIn(id) != optIn) {
                if (optIn) {
                    CarpoolFederationStore.setOptIn(postingId = id, value = true)
                    // V1.9.313: the consent is given again, so an earlier global withdrawal of this hint is moot. Only while the exchange is on:
                    // a global tombstone written by the instance switch-off must survive a consent that is re-given at that time.
                    if (CarpoolFederationStore.settings().enabled) {
                        CarpoolWithdrawalKey.current()?.let {
                            CarpoolFederationStore.forgetOwnGlobalTombstone(it.of(id))
                        }
                    }
                } else {
                    CarpoolFederationStore.withdraw(
                        targets =
                            listOf(
                                CarpoolWithdrawalTarget(postingId = id, departureDate = posting[CarpoolPostingTable.departureDate]),
                            ),
                        partnerId = null,
                        ids = CarpoolWithdrawalKey.current(),
                        now = DbClock.nowLocalDateTime(),
                        clearOptIn = true,
                        requireServed = true,
                    )
                }
                AuditLogRecorder.record(
                    actorMemberId = current.memberId,
                    actorRole = current.role,
                    entityType = AuditEntityType.CARPOOL_FEDERATION_OPT_IN,
                    entityId = id,
                    action = AuditAction.UPDATE,
                    after =
                        Json.encodeToString(
                            CarpoolFederationOptInAuditSnapshot.serializer(),
                            CarpoolFederationOptInAuditSnapshot(optIn),
                        ),
                )
            }
            singleDto(id = id, currentMemberId = current.memberId, today = today)
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // V1.9.347 (T6) "Uebersetzung der Mitfahrzentrale": ONLY the free text `notes`, ONLY for members, never for the author. The three methods
    // are appended at the END of ICarpoolService (route numbers) -- they are declared here next to the related ones.
    // ---------------------------------------------------------------------------------------------------------------------------------

    override suspend fun carpoolTranslationAvailable(): Boolean {
        val current = resolveCurrentMember(call)
        return transaction {
            requireActiveMembership(memberId = current.memberId)
            translationAvailable()
        }
    }

    /** The operator's service is ready AND the main switch AND the carpool switch are on. Inside a `transaction {}`. */
    private fun translationAvailable(): Boolean =
        deps.translation?.isOperational == true && OrganizationTranslationSwitch.loadCarpool().effective

    override suspend fun setCarpoolPostingTranslationConsent(
        postingId: String,
        consent: Boolean,
    ): CarpoolPostingDto {
        val current = resolveCurrentMember(call)
        deps.rateLimiter.checkAndRecord(memberId = current.memberId, action = CarpoolAction.DECIDE)
        val id = CarpoolParticipations.parseId(postingId)
        val dto =
            transaction {
                requireActiveMembership(memberId = current.memberId)
                val today = OrganizationTimeZone.today()
                // The trip lock comes first; the translation rows are touched last.
                val posting = CarpoolParticipations.lockPosting(id) ?: CarpoolParticipations.notFound()
                // A foreign trip (also for an admin) gets the constant not-found answer: nothing can be enumerated.
                if (posting[CarpoolPostingTable.authorMemberId] != current.memberId) CarpoolParticipations.notFound()
                if (consent && !translationAvailable()) {
                    throw ConflictException("Die automatische Übersetzung ist nicht eingeschaltet.")
                }
                // Withdrawal is always allowed. Unchanged = no write and no audit.
                val changed =
                    CarpoolTranslationConsent.set(
                        postingId = id,
                        consent = consent,
                        actorId = current.memberId,
                        now = DbClock.nowLocalDateTime(),
                    )
                if (changed) {
                    AuditLogRecorder.record(
                        actorMemberId = current.memberId,
                        actorRole = current.role,
                        entityType = AuditEntityType.CARPOOL_TRANSLATION_CONSENT,
                        entityId = id,
                        action = AuditAction.UPDATE,
                        after =
                            Json.encodeToString(
                                CarpoolTranslationConsentAuditSnapshot.serializer(),
                                CarpoolTranslationConsentAuditSnapshot(consent),
                            ),
                    )
                }
                singleDto(id = id, currentMemberId = current.memberId, today = today)
            }
        // Best effort, AFTER the commit: the real guarantee against a late write is the re-check under the trip lock.
        if (!consent) deps.translation?.cancelInFlight(type = TranslatableContentType.CARPOOL, id = id)
        return dto
    }

    override suspend fun listPostingsInLanguage(
        type: CarpoolPostingType?,
        lang: String,
    ): List<CarpoolPostingDto> {
        val current = resolveCurrentMember(call)
        // ACTIVE only (not the passenger allowlist): a guest or friend never gets a note, so there is nothing to translate for them.
        val dtos =
            transaction {
                requireActiveMembership(memberId = current.memberId)
                loadFeed(memberId = current.memberId, type = type, isMember = true)
            }
        val service = deps.translation
        if (service == null || lang !in TranslationLanguages.SUPPORTED) return dtos
        // Never the author's own trip, never a trip without a note. The model call happens HERE, after the transaction is closed.
        val candidates = dtos.filter { !it.isOwn && it.notes != null }.map { Uuid.parse(it.id) }
        if (candidates.isEmpty()) return dtos
        val batch =
            try {
                service.translateCarpoolPostings(
                    postingIds = candidates,
                    viewerMemberId = current.memberId,
                    target = lang,
                    maySpend = { deps.rateLimiter.tryAcquire(memberId = current.memberId, action = CarpoolAction.TRANSLATE) },
                    waitMs = minOf(TRANSLATION_WAIT_MS, service.waitBudgetMs),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A translation is a convenience: any operational failure means the originals (never a failed list, never a log of the language).
                return dtos
            }
        return dtos.map { dto ->
            val outcome = batch.outcomes[Uuid.parse(dto.id)]
            val translated = outcome?.takeIf { it.state == TranslationState.TRANSLATED }?.fields?.get(TranslatableField.NOTES)
            if (outcome == null || translated == null) {
                dto
            } else {
                dto.copy(
                    notesTranslated = translated,
                    notesMachineTranslated = true,
                    notesSourceLang = outcome.sourceLang,
                    notesTargetLang = outcome.requestedLang,
                )
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------------
    // V1.9.139 "Mitfahr-Nachrichten"
    // ---------------------------------------------------------------------------------------------------------------------------------

    override suspend fun sendCarpoolMessage(
        participationId: String,
        body: String,
    ): CarpoolMessagePageDto {
        val current = resolveCurrentMember(call)
        val pid = CarpoolParticipations.parseId(participationId)
        // Phase 1 -- read only: access first, then ended, empty, too long, full. A stranger never gets past the first step, so a stranger
        // cannot learn anything from the later answers and cannot spend the rate budget either.
        transaction {
            val status = requireCarpoolPassengerMembership(memberId = current.memberId)
            val access =
                CarpoolMessages.requireAccess(
                    callerId = current.memberId,
                    callerStatus = status,
                    participationId = pid,
                    lock = false,
                )
            CarpoolMessages.precheckSend(access = access, body = body)
        }
        // Phase 2 -- the rate budget, outside any transaction (Exposed repeats a block on SQLException).
        if (!deps.rateLimiter.tryAcquire(memberId = current.memberId, action = CarpoolAction.MESSAGE)) {
            throw ConflictException("Zu viele Nachrichten. Bitte warten Sie eine Minute.")
        }
        // Phase 3 -- write under the posting lock, re-checking everything.
        val (page, notice) =
            transaction {
                val status = requireCarpoolPassengerMembership(memberId = current.memberId)
                val access =
                    CarpoolMessages.requireAccess(
                        callerId = current.memberId,
                        callerStatus = status,
                        participationId = pid,
                        lock = true,
                    )
                val notice =
                    CarpoolMessages.insert(
                        access = access,
                        body = body,
                        now = DbClock.nowLocalDateTime(),
                        mailEnabled = deps.notifier.mailEnabled,
                    )
                CarpoolMessages.page(access = access, beforeId = null) to notice
            }
        notice?.let { deps.notifier.dispatch(listOf(it)) }
        return page
    }

    override suspend fun carpoolMessages(
        participationId: String,
        beforeId: String?,
    ): CarpoolMessagePageDto {
        val current = resolveCurrentMember(call)
        val pid = CarpoolParticipations.parseId(participationId)
        val before = beforeId?.let { CarpoolParticipations.parseId(it) }
        return transaction {
            val status = requireCarpoolPassengerMembership(memberId = current.memberId)
            val access =
                CarpoolMessages.requireAccess(
                    callerId = current.memberId,
                    callerStatus = status,
                    participationId = pid,
                    lock = false,
                )
            CarpoolMessages.page(access = access, beforeId = before)
        }
    }

    override suspend fun endCarpoolThread(participationId: String): CarpoolMessagePageDto {
        val current = resolveCurrentMember(call)
        val pid = CarpoolParticipations.parseId(participationId)
        // Idempotent, but it shares the budget of confirm/decline/withdraw; counted only after the access check (read-only phase first).
        transaction {
            val status = requireCarpoolPassengerMembership(memberId = current.memberId)
            CarpoolMessages.requireAccess(callerId = current.memberId, callerStatus = status, participationId = pid, lock = false)
        }
        deps.rateLimiter.checkAndRecord(memberId = current.memberId, action = CarpoolAction.DECIDE)
        return transaction {
            val status = requireCarpoolPassengerMembership(memberId = current.memberId)
            val access =
                CarpoolMessages.requireAccess(
                    callerId = current.memberId,
                    callerStatus = status,
                    participationId = pid,
                    lock = true,
                )
            CarpoolMessages.end(access = access, now = DbClock.nowLocalDateTime())
            CarpoolMessages.page(access = access, beforeId = null)
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------------

    private fun baseQuery() =
        CarpoolPostingTable
            .join(MemberTable, JoinType.INNER, CarpoolPostingTable.authorMemberId, MemberTable.id)
            .selectAll()

    private fun singleDto(
        id: Uuid,
        currentMemberId: Uuid,
        today: LocalDate,
    ): CarpoolPostingDto {
        val row = baseQuery().where { CarpoolPostingTable.id eq id }.singleOrNull() ?: CarpoolParticipations.notFound()
        return toDtos(rows = listOf(row), currentMemberId = currentMemberId, today = today, isMember = true).single()
    }

    /** Builds the DTOs of a whole feed with three grouped queries (no per-row query). */
    private fun toDtos(
        rows: List<ResultRow>,
        currentMemberId: Uuid,
        today: LocalDate,
        isMember: Boolean,
    ): List<CarpoolPostingDto> {
        val ids = rows.map { it[CarpoolPostingTable.id] }
        val confirmed = CarpoolParticipations.confirmedCounts(ids)
        val own = CarpoolParticipations.ownParticipations(postingIds = ids, personId = currentMemberId)
        val ownPostingIds = rows.filter { it[CarpoolPostingTable.authorMemberId] == currentMemberId }.map { it[CarpoolPostingTable.id] }
        val openRequests = CarpoolParticipations.openRequestCounts(ownPostingIds)
        return rows.map { row ->
            val postingId = row[CarpoolPostingTable.id]
            val isOwn = row[CarpoolPostingTable.authorMemberId] == currentMemberId
            val mine = own[postingId]
            val myStatus = mine?.get(CarpoolParticipationTable.status)
            val seats = row[CarpoolPostingTable.seatsOffered]
            CarpoolPostingDto(
                id = postingId.toString(),
                type = row[CarpoolPostingTable.type],
                fromPlace = row[CarpoolPostingTable.fromPlace],
                toPlace = row[CarpoolPostingTable.toPlace],
                departureDate = row[CarpoolPostingTable.departureDate],
                departureTime = row[CarpoolPostingTable.departureTime]?.toKotlinLocalTime(),
                seatsOffered = seats,
                // The free text may hold a phone number meant for members: a guest or friend never gets it.
                notes = if (isMember) row[CarpoolPostingTable.notes] else null,
                // A guest or friend sees the name only for their own CONFIRMED ride (anti-enumeration of members, Art. 9 GDPR).
                authorDisplayName =
                    if (isMember || isOwn || myStatus == CarpoolParticipationStatus.CONFIRMED) {
                        row[MemberTable.displayName]
                    } else {
                        CarpoolPrivacy.HIDDEN_NAME
                    },
                isOwn = isOwn,
                isPast = row[CarpoolPostingTable.departureDate] < today,
                createdAt = row[CarpoolPostingTable.createdAt],
                seatsFree = seats?.let { maxOf(0, it - (confirmed[postingId] ?: 0)) },
                myParticipation =
                    mine?.let {
                        CarpoolMyParticipationRef(
                            id = it[CarpoolParticipationTable.id].toString(),
                            status = it[CarpoolParticipationTable.status],
                            initiator = it[CarpoolParticipationTable.initiator],
                        )
                    },
                meetingNote =
                    if (isOwn || myStatus == CarpoolParticipationStatus.CONFIRMED) row[CarpoolPostingTable.meetingNote] else null,
                openRequests = if (isOwn) openRequests[postingId] ?: 0 else 0,
                // Only the owner sees the consent flag; everybody else (also guests and friends) always gets false.
                federationOptIn = isOwn && row[CarpoolPostingTable.federationOptIn],
                // V1.9.347: same rule -- only the author sees the flag of the translation consent.
                translationConsent = isOwn && row[CarpoolPostingTable.translationConsent],
            )
        }
    }
}
