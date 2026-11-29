package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.CarpoolFederationAvailabilityDto
import network.lapis.cloud.shared.domain.CarpoolFederationReachDto
import network.lapis.cloud.shared.domain.CarpoolInviteeCandidateDto
import network.lapis.cloud.shared.domain.CarpoolMessagePageDto
import network.lapis.cloud.shared.domain.CarpoolMyParticipationDto
import network.lapis.cloud.shared.domain.CarpoolParticipantDto
import network.lapis.cloud.shared.domain.CarpoolParticipationStatus
import network.lapis.cloud.shared.domain.CarpoolPassengerHintDto
import network.lapis.cloud.shared.domain.CarpoolPostingDto
import network.lapis.cloud.shared.domain.CarpoolPostingInput
import network.lapis.cloud.shared.domain.CarpoolPostingType
import network.lapis.cloud.shared.domain.DirectMessageDto
import network.lapis.cloud.shared.domain.PartnerCarpoolHintPageDto

/**
 * Welle V1.9.12 "Mitfahrzentrale" -- ORGANIZATION_MEMBER-exklusiv (jede Methode gattet über
 * `requireActiveMembership`, kein eigenes `NavVisibility`-Prädikat nötig, siehe
 * `network.lapis.cloud.server.rpc.CarpoolService` KDoc "1a"). Kontaktaufnahme läuft über eine ganz
 * normale Direktnachricht ([contactAuthor] löst den Empfänger serverseitig auf und ruft
 * `network.lapis.cloud.server.rpc.insertDirectMessage`) -- für den Erstkontakt gibt es kein eigenes Carpool-Nachrichtensystem.
 * Seit V1.9.139 gibt es einen engen Verlauf je BESTÄTIGTER Mitfahrt (nur Fahrer und diese Person, siehe die drei letzten Methoden); die
 * Direktnachrichten selbst bleiben unverändert Mitgliedern vorbehalten.
 */
@RpcService
interface ICarpoolService {
    /** Nur zukünftige Einträge (departure_date >= heute), max. 200, sortiert Datum/Zeit/Erstellung. */
    suspend fun listPostings(type: CarpoolPostingType? = null): List<CarpoolPostingDto>

    /** Auch abgelaufene, noch nicht endgültig gelöschte eigene Einträge (isPast = true). */
    suspend fun listMyPostings(): List<CarpoolPostingDto>

    suspend fun createPosting(input: CarpoolPostingInput): CarpoolPostingDto

    suspend fun updatePosting(
        id: String,
        input: CarpoolPostingInput,
    ): CarpoolPostingDto

    suspend fun deletePosting(id: String)

    /** Löst den Autor serverseitig auf; wirft bei abgelaufenem/unbekanntem/eigenem Posting. */
    suspend fun contactAuthor(
        postingId: String,
        message: String,
    ): DirectMessageDto

    // ---- V1.9.125 "Mitfahrten": appended at the END -- Kilua RPC numbers its routes by declaration order, never reorder. ----

    /** Passenger allowlist (ACTIVE/GUEST/FRIEND): asks to ride along on an OFFER. Idempotent while OPEN/CONFIRMED. */
    suspend fun requestParticipation(postingId: String): CarpoolMyParticipationDto

    /**
     * Driver (ACTIVE): exact-name search among people who may ride along. Both parts at least 3 characters, at most 3 hits, no prefix match.
     * Always the same answer shape: an empty list for "nobody", "too short" and "rate limited" alike (no enumeration oracle).
     */
    suspend fun findInvitee(
        firstName: String,
        lastName: String,
    ): List<CarpoolInviteeCandidateDto>

    /** Driver (ACTIVE), author of the offer: invites the person behind a [findInvitee] token. */
    suspend fun inviteParticipant(
        postingId: String,
        personRef: String,
    ): CarpoolParticipantDto

    /** Passenger allowlist: the OTHER side of the initiator confirms. Answers the new status. */
    suspend fun confirmParticipation(participationId: String): CarpoolParticipationStatus

    /** Passenger allowlist: the OTHER side of the initiator declines. */
    suspend fun declineParticipation(participationId: String): CarpoolParticipationStatus

    /** Passenger allowlist: the person or the driver withdraws (from OPEN or CONFIRMED). */
    suspend fun withdrawParticipation(participationId: String): CarpoolParticipationStatus

    /** Passenger allowlist: "Meine Mitfahrten", waiting items first. Declined/withdrawn entries disappear 7 days after the decision. */
    suspend fun listMyParticipations(): List<CarpoolMyParticipationDto>

    /** Driver (ACTIVE), author of the offer only. */
    suspend fun listParticipants(postingId: String): List<CarpoolParticipantDto>

    /** Driver (ACTIVE), author of an OFFER only: meeting point and time, at most 200 characters; blank clears it. */
    suspend fun setMeetingNote(
        postingId: String,
        note: String?,
    ): CarpoolPostingDto

    /**
     * ACTIVE: numbers only -- the confirmed passengers on the caller's OWN offers in [from]..[to] (at most 62 days); `confirmedPassengers == 0`
     * when there are none. (Not nullable: the Kilua RPC code generator cannot express a nullable object return type.)
     */
    suspend fun getPassengerHint(
        from: LocalDate,
        to: LocalDate,
    ): CarpoolPassengerHintDto

    // ---- V1.9.139 "Mitfahr-Nachrichten": appended at the END -- Kilua RPC numbers routes by declaration order, never reorder. ----

    /**
     * Passenger allowlist, but only for the driver and the CONFIRMED person of this participation (anything else: the constant not-found
     * answer). Sends one message (at most 1000 characters, ten per minute, 200 per history) and answers the first page.
     */
    suspend fun sendCarpoolMessage(
        participationId: String,
        body: String,
    ): CarpoolMessagePageDto

    /** Same access as [sendCarpoolMessage]: a page, newest first; [beforeId] is the id of the oldest message already loaded. */
    suspend fun carpoolMessages(
        participationId: String,
        beforeId: String?,
    ): CarpoolMessagePageDto

    /** Same access: closes the history for both sides (idempotent). The messages stay readable until they are deleted. */
    suspend fun endCarpoolThread(participationId: String): CarpoolMessagePageDto

    // ---- V1.9.311 "Mitfahrzentrale-Foederation" W1: appended at the END. ----

    /** ACTIVE: is the carpool exchange switched on for this server? (Members cannot call the admin service.) */
    suspend fun getCarpoolFederationAvailability(): CarpoolFederationAvailabilityDto

    /**
     * ACTIVE, author of an OFFER only (a foreign trip is the constant not-found answer, also for an admin): gives or withdraws the consent to pass a
     * short hint to partner organisations. `true` needs the exchange switched on and a postcode on both places, otherwise a conflict; `false` is
     * always allowed. Unchanged = no write and no audit.
     */
    suspend fun setCarpoolPostingFederationOptIn(
        postingId: String,
        optIn: Boolean,
    ): CarpoolPostingDto

    // ---- V1.9.317 "Mitfahrzentrale-Foederation" W5: appended at the END. ----

    /** ACTIVE: received partner hints (4 fields each), sorted by day; empty while the exchange is off. [page] 0..9, otherwise a bad request. */
    suspend fun listPartnerCarpoolHints(page: Int): PartnerCarpoolHintPageDto

    /** ACTIVE: the labels of the direct partners that can really pull our feed, and the reach of the pass-on; empty / 0 while the exchange is off. */
    suspend fun getCarpoolFederationReach(): CarpoolFederationReachDto

    // ---- V1.9.347 (T6) "Uebersetzung der Mitfahrzentrale": appended at the END (Kilua RPC numbers the routes by declaration order). ----

    /** ACTIVE: can a note be translated on this server right now (the operator's service is ready AND the main switch AND the carpool switch are on)? */
    suspend fun carpoolTranslationAvailable(): Boolean

    /**
     * ACTIVE, author only (a foreign trip is the constant not-found answer, also for an admin): gives or withdraws the consent to a machine translation
     * of the note of this trip (any trip type). `true` needs [carpoolTranslationAvailable] (otherwise a conflict); `false` is always allowed and deletes the
     * stored translations of the trip. Unchanged = no write and no audit. The note itself is never changed.
     */
    suspend fun setCarpoolPostingTranslationConsent(
        postingId: String,
        consent: Boolean,
    ): CarpoolPostingDto

    /**
     * ACTIVE only (NOT on the passenger allowlist -- guests and friends get no note at all): the feed of [listPostings] with the notes of other
     * members' trips translated into [lang] where that is allowed (consent, switches, trip open). [lang] outside the eight supported codes yields the
     * originals. The original stays in `notes`; a translation arrives in `notesTranslated`. A translation that is not ready within a short wait is
     * simply absent (the next load finds it).
     */
    suspend fun listPostingsInLanguage(
        type: CarpoolPostingType?,
        lang: String,
    ): List<CarpoolPostingDto>
}
