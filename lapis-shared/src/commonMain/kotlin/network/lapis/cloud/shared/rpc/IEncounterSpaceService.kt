package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.EncounterConsentInput
import network.lapis.cloud.shared.domain.EncounterEntryDto
import network.lapis.cloud.shared.domain.EncounterEntryInfoDto
import network.lapis.cloud.shared.domain.EncounterFloorDto
import network.lapis.cloud.shared.domain.EncounterKnockAnswerDto
import network.lapis.cloud.shared.domain.EncounterKnockReply
import network.lapis.cloud.shared.domain.EncounterKnockStateDto
import network.lapis.cloud.shared.domain.EncounterMapAnchor
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterMapSelfDto
import network.lapis.cloud.shared.domain.EncounterMapSnapshotDto
import network.lapis.cloud.shared.domain.EncounterPresentDto
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import network.lapis.cloud.shared.domain.EncounterProximityTokenDto
import network.lapis.cloud.shared.domain.EncounterSpaceDto
import network.lapis.cloud.shared.domain.EncounterSpaceInput
import network.lapis.cloud.shared.domain.EncounterSpaceRoleAssignmentInput
import network.lapis.cloud.shared.domain.EncounterSpaceRoleDto
import network.lapis.cloud.shared.domain.EncounterTableDto
import network.lapis.cloud.shared.domain.EncounterTableTokenAnswer
import network.lapis.cloud.shared.domain.EncounterTableTokenDto

/**
 * Welle V1.9.61 "Begegnungsraum" (B1, server side): standing rooms with a pulpit and a listening congregation (first theme: a church
 * service), built on the LiveKit conference stack but with a different authority model and strict data minimisation (Art. 9 GDPR:
 * attending a church service can reveal religious belief). Full design: `docs/architecture/encounter-space.adoc`.
 *
 * **Access matrix** (all re-derived from the database on every call, never cached; "office holder" = holds a PULPIT/STEWARD role in the
 * space AND currently has status ACTIVE; "BOARD/ADMIN" = global privileged role):
 * - [listSpaces]/[getSpace]/[getEntryInfo]: every conference-eligible caller (ACTIVE; GUEST/FRIEND only for spaces with
 *   `MEMBERS_AND_GUESTS`). An archived space is visible to BOARD/ADMIN only.
 * - [createSpace]/[updateSpace]/[archiveSpace]/[listSpaceRoles]/[setSpaceRoles]: BOARD/ADMIN only.
 * - [openSpace]/[closeSpace]: office holder or BOARD/ADMIN.
 * - [enterSpace]: conference-eligible callers while the space is open and the caller is not removed. Only office holders receive a token
 *   that may publish audio/video; BOARD/ADMIN without an office listen only (but may moderate).
 * - [leaveSpace]: every authenticated caller, for their own presence.
 * - [listPresent]: only a person who is currently present sees who is present -- BOARD/ADMIN who are not present see nothing.
 * - [selectSeat]: only a CONGREGATION person who is present in the open session, for their OWN seat (no member id parameter).
 * - [removeFromSpace]/[silenceInSpace]: office holder or BOARD/ADMIN; a STEWARD may not act against a PULPIT/STEWARD/BOARD/ADMIN.
 * - [joinTable]/[leaveTable]/[tableToken]/[listTables] (V1.9.80, assembly profile with tables enabled only): a CONGREGATION person present in
 *   the open session, for their OWN table. Office holders never receive a table token (they do not listen in).
 * - [quietTable]/[sendToPlenum] (V1.9.80): office holder or BOARD/ADMIN; [sendToPlenum] follows the protection rules of [removeFromSpace].
 * - [grantFloor]/[extendFloor] (V1.9.138): ACTIVE PULPIT/STEWARD of THIS space who is present in the open session -- BOARD/ADMIN without an
 *   office may not. [endFloor]: the same people OR the person who has the floor. [floorState]: everybody who is present (fields by role).
 *
 * Kilua transmits only the exception TYPE: [NotFoundException] unknown/invisible id, [ForbiddenException] not allowed,
 * [ConflictException] state conflict (closed, full, throttled, consent missing), [BadRequestException] invalid input.
 */
@RpcService
interface IEncounterSpaceService {
    /** Every space the caller may see, newest first (at most 200). Archived spaces only for BOARD/ADMIN. */
    suspend fun listSpaces(): List<EncounterSpaceDto>

    suspend fun getSpace(spaceId: String): EncounterSpaceDto

    /** Whether [enterSpace] needs a consent, and the text to show. */
    suspend fun getEntryInfo(spaceId: String): EncounterEntryInfoDto

    /**
     * `input.profile`/`input.reactions` `null` = church service with its default reactions. `input.notifyMode` `null` = NONE (V1.9.76:
     * BOARD/ADMIN only, like the whole configuration).
     */
    suspend fun createSpace(input: EncounterSpaceInput): EncounterSpaceDto

    /**
     * `input.profile`/`input.reactions` `null` = unchanged. A real change of either is a [ConflictException] while a session is open
     * (the room's vocabulary and reaction set cannot change under people who are present).
     */
    suspend fun updateSpace(
        spaceId: String,
        input: EncounterSpaceInput,
    ): EncounterSpaceDto

    /** Archives a CLOSED space ([ConflictException] while a session is open). Idempotent. */
    suspend fun archiveSpace(spaceId: String): EncounterSpaceDto

    suspend fun listSpaceRoles(spaceId: String): List<EncounterSpaceRoleDto>

    /** Replace-all, at most 20 assignments, no duplicate member, every member must be ACTIVE. */
    suspend fun setSpaceRoles(
        spaceId: String,
        assignments: List<EncounterSpaceRoleAssignmentInput>,
    ): List<EncounterSpaceRoleDto>

    /** Opens a session (a new LiveKit room). Idempotent: an already open session is returned unchanged. */
    suspend fun openSpace(spaceId: String): EncounterSpaceDto

    /** Closes the session, deletes the LiveKit room and every trace of who was present. Idempotent. */
    suspend fun closeSpace(spaceId: String): EncounterSpaceDto

    /**
     * Enters the open session. [consent] is required for a non-member who has not yet acknowledged the CURRENT text (see [getEntryInfo]);
     * for an ACTIVE member it is ignored and nothing is stored.
     */
    suspend fun enterSpace(
        spaceId: String,
        consent: EncounterConsentInput?,
    ): EncounterEntryDto

    /** Deletes the caller's presence row (no "left at" kept). Idempotent. */
    suspend fun leaveSpace(spaceId: String)

    /** The people currently present; only for someone who is present themselves ([ForbiddenException] otherwise). */
    suspend fun listPresent(spaceId: String): List<EncounterPresentDto>

    /**
     * V1.9.79: sets (or with `null` releases) the caller's own seat. Only a CONGREGATION person present in the open session.
     * [ConflictException] = seat taken; [ServiceBusyException] = throttled or seat table full; [BadRequestException] = seat out of
     * range; [ForbiddenException] = not present / closed / office holder. Returns the presence list (as [listPresent]) with seats.
     * Writes no audit entry and no log line (Art. 9).
     */
    suspend fun selectSeat(
        spaceId: String,
        seat: Int?,
    ): List<EncounterPresentDto>

    /** Disconnects a person and blocks re-entry for the rest of this session. Writes no audit entry (Art. 9). */
    suspend fun removeFromSpace(
        spaceId: String,
        memberId: String,
    )

    /** Takes the person's data channel away (reactions) until the session ends: disconnects them; they re-enter without `canPublishData`. */
    suspend fun silenceInSpace(
        spaceId: String,
        memberId: String,
    )

    /**
     * V1.9.80: sits the caller at [table]/[seat] (both 0-based) and returns the token of the table's own audio room. Frees the benches
     * seat and a previous table seat. [ConflictException] = seat taken; [ServiceBusyException] = throttled or session table full;
     * [BadRequestException] = out of range; [ForbiddenException] = tables off, not present, closed, blocked, office holder.
     * Writes no audit entry and no log line (Art. 9).
     */
    suspend fun joinTable(
        spaceId: String,
        table: Int,
        seat: Int,
    ): EncounterTableTokenDto

    /** V1.9.80: leaves the caller's table (back to the plenum). Idempotent. */
    suspend fun leaveTable(spaceId: String)

    /**
     * V1.9.80: a fresh token for the table the caller currently sits at (after a room rotation); the answer's `token` is `null` if the
     * caller sits nowhere (any more). [ServiceBusyException] = throttled.
     */
    suspend fun tableToken(spaceId: String): EncounterTableTokenAnswer

    /** V1.9.80: the tables with their occupied seat numbers (no persons); only for someone who is present. Empty if tables are off. */
    suspend fun listTables(spaceId: String): List<EncounterTableDto>

    /** V1.9.80: silences ([quiet] `true`, for five minutes) or releases a table; nobody there can speak while it is quieted. */
    suspend fun quietTable(
        spaceId: String,
        table: Int,
        quiet: Boolean,
    )

    /** V1.9.80: moves a person from a table back to the plenum. Same protection rules as [removeFromSpace]; no audit entry. */
    suspend fun sendToPlenum(
        spaceId: String,
        memberId: String,
    )

    /**
     * V1.9.95 -- the blessing: only an ACTIVE PULPIT office holder who is present, in an open CHURCH_SERVICE space. Nothing is stored,
     * counted or audited. [ForbiddenException] (one message for every refusal) otherwise. A second blessing within 10 s per session is
     * silently swallowed (Unit). A failed delivery is not reported.
     */
    suspend fun blessSpace(spaceId: String)

    /**
     * V1.9.96 -- the bell: exactly the rights of [blessSpace] (ACTIVE PULPIT office holder, present, open CHURCH_SERVICE space). Nothing
     * is stored, counted or audited. [ForbiddenException] (one message for every refusal) otherwise. A second bell within 10 s per
     * session is silently swallowed (Unit). A failed delivery is not reported.
     */
    suspend fun ringBell(spaceId: String)

    /**
     * V1.9.138 -- gives the person [memberId] (CONGREGATION, present, not silenced, not at a table, connected) the floor for 120 seconds:
     * the server raises that ONE live LiveKit connection to microphone-only publishing. Only PULPIT/STEWARD of this space who are present
     * ([ForbiddenException], one bare answer for every refusal). One person at a time ([ConflictException] while somebody has the floor).
     * Nothing is stored, audited or logged with a person. There is deliberately no duration parameter.
     */
    suspend fun grantFloor(
        spaceId: String,
        memberId: String,
    ): EncounterFloorDto

    /** V1.9.138 -- adds [seconds] (60 or 120) to the running floor; the total never exceeds 10 minutes ([BadRequestException]). Same rights as [grantFloor]. */
    suspend fun extendFloor(
        spaceId: String,
        seconds: Int,
    ): EncounterFloorDto

    /** V1.9.138 -- ends the running floor now: PULPIT/STEWARD of this space (present) or the person who has the floor. Idempotent after the rights check. */
    suspend fun endFloor(spaceId: String)

    /** V1.9.138 -- the floor as the caller may see it; only for somebody present ([ForbiddenException] otherwise). */
    suspend fun floorState(spaceId: String): EncounterFloorDto

    // ── Grid map (V1.9.166, stage 3 wave 1) ────────────────────────────────
    // Access matrix: only an ACTIVE member who is present (guests and friends get the same bare ForbiddenException as everybody else who
    // fails the gate, before the space is even looked up). The positions live in server memory only; there is no coordinate and no member id
    // parameter, so "next to" is guaranteed by the API itself and there is nothing to forge. [ServiceBusyException] = throttled / map full.

    /** Puts the caller on the map at the nearest free tile to the entrance (idempotent). Only CONGREGATION people; releases a bench or table seat. */
    suspend fun mapEnter(spaceId: String): EncounterMapSelfDto

    /** One step in [direction]. The facing always changes; a wall or another person yields [EncounterMapMove.BLOCKED], a fast caller [EncounterMapMove.THROTTLED]. */
    suspend fun mapStep(
        spaceId: String,
        direction: EncounterMapFacing,
    ): EncounterMapSelfDto

    /** Jumps to the nearest free tile of [anchor] (at most once every three seconds). */
    suspend fun mapTeleport(
        spaceId: String,
        anchor: EncounterMapAnchor,
    ): EncounterMapSelfDto

    /** Takes the caller off the map. Idempotent. */
    suspend fun mapLeave(spaceId: String)

    /** The positions of everybody on the map plus the caller's own; also for office holders (read only). Registers the caller for the packets. */
    suspend fun mapSnapshot(spaceId: String): EncounterMapSnapshotDto

    /**
     * V1.9.359 -- jumps to the nearest free tile of the jump-target table number [table] (0 = letter A) of the session's map template.
     * Shares the one-jump-per-second lock with [mapTeleport]. Appended LAST: the load-test route index (33) depends on the order.
     * A caller who is not on the map gets the bare [ForbiddenException]; an index the template does not have a bare bad request.
     */
    suspend fun mapTeleportToTable(
        spaceId: String,
        table: Int,
    ): EncounterMapSelfDto

    // ── Proximity audio (V1.9.362, stage 3 wave 4) ─────────────────────────
    // No coordinate, member id or track id parameter: there is nothing to forge. Appended LAST: the load-test route indexes 34..36 depend on it.

    /**
     * V1.9.362 -- switches "Hoeren in der Naehe" on or off for the open session (memory only; every activation creates a NEW proximity room).
     * Only office holders / BOARD / ADMIN. A bare [ForbiddenException] while the instance switch is off or for guests/friends.
     */
    suspend fun setProximityAudio(
        spaceId: String,
        active: Boolean,
    ): EncounterProximityStateDto

    /** V1.9.362 -- a 30 second join credential for the proximity room. Only for a person standing on the map (not at a table) while the function is on. */
    suspend fun proximityToken(spaceId: String): EncounterProximityTokenDto

    /** V1.9.362 -- whether the function is on right now (only for present members). */
    suspend fun proximityState(spaceId: String): EncounterProximityStateDto

    /**
     * V1.9.365 -- moderation lock: switches the stored room option "video bubbles at tables" OFF (never on). Office holders / BOARD / ADMIN;
     * a bare [ForbiddenException] otherwise. Rotates every table room of the open session that holds a camera grant.
     */
    suspend fun lockVideoBubbles(spaceId: String): EncounterSpaceDto

    /**
     * V1.9.366 -- knock at an occupied table (room option "knocking"). Memory only, never stored. [EncounterKnockOutcome.NOT_NEEDED] when
     * nobody else sits there (or the caller already does). Gate as for [joinTable]: present congregation, not blocked, may use tables.
     */
    suspend fun knock(
        spaceId: String,
        table: Int,
    ): EncounterKnockAnswerDto

    /** V1.9.366 -- a person who sits at the table answers a request. An unknown, expired or foreign [requestId] is always [EncounterKnockReply.GONE]. */
    suspend fun answerKnock(
        spaceId: String,
        requestId: String,
        accept: Boolean,
    ): EncounterKnockReply

    /** V1.9.366 -- withdraws the caller's own request and any grant (idempotent). */
    suspend fun withdrawKnock(spaceId: String)

    /** V1.9.366 -- the caller's own request/grant and the requests at the table the caller sits at. */
    suspend fun knockState(spaceId: String): EncounterKnockStateDto
}
